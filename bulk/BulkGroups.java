package au.com.thedehnes.keycloak;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.keycloak.Config;
import org.keycloak.cluster.ClusterProvider;
import org.keycloak.events.*;
import org.keycloak.events.admin.*;
import org.keycloak.models.*;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.models.utils.PostMigrationEvent;
import org.keycloak.timer.TimerProvider;

/** Database-backed, opt-in group expansion for a small federated realm. */
public final class BulkGroups implements EventListenerProviderFactory {
    static final String ID = "homelab-bulk-groups";
    static final String SCIM = "keycloak-scim-outbound";
    static final String PREFIX = "homelab.bulk.";
    static final String OWNED = PREFIX + "owned.";
    static final String TARGET = PREFIX + "target.";
    static final System.Logger LOG = System.getLogger(BulkGroups.class.getName());
    private final AtomicBoolean dirty = new AtomicBoolean(true);
    private volatile long nextRun;

    public String getId() { return ID; }
    public void init(Config.Scope scope) {}
    public void close() {}

    public EventListenerProvider create(KeycloakSession session) {
        return new EventListenerProvider() {
            public void close() {}
            public void onEvent(Event event) {}
            public void onEvent(AdminEvent event, boolean includeRepresentation) {
                if (event.getError() == null && EnumSet.of(ResourceType.USER, ResourceType.GROUP,
                    ResourceType.GROUP_MEMBERSHIP, ResourceType.REALM).contains(event.getResourceType())) {
                    dirty.set(true);
                }
            }
        };
    }

    public void postInit(KeycloakSessionFactory factory) {
        factory.register(event -> {
            if (event instanceof PostMigrationEvent) {
                KeycloakModelUtils.runJobInTransaction(factory, s ->
                    s.getProvider(TimerProvider.class).schedule(() -> tick(factory), 10000, ID));
            }
        });
    }

    // Read committed memberships after the caller's transaction. A periodic scan
    // also repairs missed events after restarts, imports or concurrent requests.
    private void tick(KeycloakSessionFactory factory) {
        if (!dirty.getAndSet(false) && System.currentTimeMillis() < nextRun) return;
        try {
            KeycloakModelUtils.runJobInTransaction(factory, session -> {
                RealmModel realm = session.realms().getRealmByName(System.getenv().getOrDefault("HOMELAB_BULK_REALM", "homelab"));
                if (realm == null || !realm.isEnabled() || realm.getEventsListenersStream().noneMatch(ID::equals)) return;
                session.getContext().setRealm(realm);
                session.getProvider(ClusterProvider.class).executeIfNotExecuted(ID + "-" + realm.getId(), 180, () -> {
                    sync(session, realm);
                    return true;
                });
            });
            nextRun = System.currentTimeMillis() + 120000;
        } catch (RuntimeException ex) {
            dirty.set(true);
            LOG.log(System.Logger.Level.ERROR, "Bulk group reconciliation failed", ex);
        }
    }

    private static boolean matches(GroupModel group, String name) {
        return group != null && group.getParentId() == null && name.equals(group.getName());
    }

    static void sync(KeycloakSession session, RealmModel realm) {
        Map<String,String> attrs = realm.getAttributes();
        if (!"1".equals(attrs.get(PREFIX + "version"))) return;
        Map<String,String> targets = new TreeMap<>();
        Set<String> ids = new HashSet<>();
        attrs.forEach((key,id) -> {
            if (key.startsWith(TARGET)) {
                String name = key.substring(TARGET.length());
                if (!name.matches("[a-z0-9-]+-(admins|users)") || !ids.add(id)) throw new IllegalStateException("Invalid bulk target");
                targets.put(name,id);
            }
        });
        if (targets.isEmpty()) throw new IllegalStateException("Missing service pins");
        Map<String,String> sources = new HashMap<>();
        Set<String> subjects = new HashSet<>();
        Set<String> defaults = realm.getDefaultGroupsStream().map(GroupModel::getId).collect(Collectors.toSet());
        for (String role : List.of("users","admins")) {
            String id = Objects.requireNonNull(attrs.get(PREFIX + "source." + role));
            if (!ids.add(id)) throw new IllegalStateException("Overlapping group pins");
            GroupModel group = realm.getGroupById(id);
            if (matches(group, role.equals("users") ? "All Users" : "All Admins") && !defaults.contains(id)) {
                sources.put(role,id);
                session.users().getGroupMembersStream(realm,group).map(UserModel::getId).forEach(subjects::add);
            } else {
                LOG.log(System.Logger.Level.ERROR, "Bulk group deleted, moved, renamed or made default: " + role);
            }
        }
        attrs.keySet().stream().filter(k -> k.startsWith(OWNED)).map(k -> k.substring(OWNED.length())).forEach(subjects::add);
        EventListenerProvider scim = realm.getEventsListenersStream().anyMatch(SCIM::equals)
            ? Objects.requireNonNull(session.getProvider(EventListenerProvider.class, SCIM)) : null;
        int changes = 0;
        for (String subject : subjects) {
            UserModel user = session.users().getUserById(realm,subject);
            String key = OWNED + subject;
            if (user == null) {
                realm.removeAttribute(key);
                continue;
            }
            Set<String> prior = new TreeSet<>();
            if (attrs.containsKey(key)) prior.addAll(Arrays.asList(attrs.get(key).split(",")));
            if (!targets.values().containsAll(prior)) throw new IllegalStateException("Unexpected managed membership");
            Set<String> joined = user.getGroupsStream().map(GroupModel::getId).collect(Collectors.toSet());
            Set<String> selected = new HashSet<>();
            if (user.isEnabled() && user.getFederationLink() != null)
                sources.forEach((role,id) -> { if (joined.contains(id)) selected.add(role); });

            // Revoke privileged groups first. Provision users before sending their roles.
            for (boolean grant : new boolean[]{false,true}) {
                for (String role : grant ? List.of("users","admins") : List.of("admins","users")) {
                    for (var target : targets.entrySet()) {
                        String name = target.getKey(), id = target.getValue();
                        if (!name.endsWith("-"+role)) continue;
                        GroupModel group = realm.getGroupById(id);
                        boolean wanted = selected.contains(role) && matches(group,name);
                        if (grant != wanted) continue;
                        if (!grant) {
                            if (!prior.remove(id) || !joined.contains(id) || group == null) continue;
                            user.leaveGroup(group);
                        } else {
                            if (joined.contains(id)) continue; // Never adopt a pre-existing manual grant.
                            if ("nextcloud-users".equals(name)) {
                                String expected = "keycloak-" + subject;
                                String existing = user.getFirstAttribute("nextcloud_uid");
                                if (user.getEmail() == null || existing != null && !expected.equals(existing)) {
                                    LOG.log(System.Logger.Level.WARNING, "Check protected Nextcloud ID or missing email");
                                    continue;
                                }
                                if (existing == null) user.setSingleAttribute("nextcloud_uid", expected);
                            }
                            user.joinGroup(group);
                            prior.add(id);
                        }
                        changes++;
                        if (scim != null) notifyScim(scim,realm,subject,id,grant);
                    }
                }
            }
            String value = String.join(",",prior);
            if (!value.equals(attrs.getOrDefault(key,""))) {
                if (value.isEmpty()) realm.removeAttribute(key);
                else realm.setAttribute(key,value);
            }
        }
        LOG.log(System.Logger.Level.INFO, "Bulk groups checked " + subjects.size() + " accounts, " + changes + " changes");
    }

    // Model joins do not produce REST admin events. Dispatch only to the
    // configured SCIM provider, avoiding recursive application of this handler.
    private static void notifyScim(EventListenerProvider scim, RealmModel realm, String subject, String id, boolean grant) {
        AdminEvent event = new AdminEvent();
        event.setId(UUID.randomUUID().toString());
        event.setTime(System.currentTimeMillis());
        event.setRealmId(realm.getId());
        event.setRealmName(realm.getName());
        event.setResourceType(ResourceType.GROUP_MEMBERSHIP);
        event.setOperationType(grant ? OperationType.CREATE : OperationType.DELETE);
        event.setResourcePath("users/" + subject + "/groups/" + id);
        scim.onEvent(event,false);
    }
}
