# Keycloak with SCIM, Home IdP Discovery and privacyIDEA

This repository builds an optimized Keycloak 26.8.3 image for PostgreSQL with health endpoints enabled. The public Linux amd64 image is [on GHCR](https://github.com/users/rdehne1607/packages/container/keycloak).

```sh
docker pull ghcr.io/rdehne1607/keycloak:26.8.3-2
./test.sh ghcr.io/rdehne1607/keycloak:26.8.3-2
```

For an immutable deployment, use `ghcr.io/rdehne1607/keycloak@sha256:52a61d9d18fd6302491087032bf98c343ee31cf3abde69a37ec63a48fa9ae8a4`.

## Build and test

Use Bash, Git, curl, sha256sum, Maven, JDK 21 and Docker on Linux. Point JAVA_HOME at JDK 21. Run `./build.sh` from a clean checkout. To choose a local tag, run `./build.sh keycloak:local`.

The build fetches a fixed SCIM source revision, runs its Maven tests against Keycloak 26.8.3, verifies both downloaded JARs by SHA-256, compiles the bulk group listener and copies the four providers into a temporary build context. The Dockerfile pins the Keycloak base digest. The offline smoke test checks the installed JARs and server version.

| Provider | Build input |
| --- | --- |
| [SCIM Outbound](https://github.com/TerminSolutions/keycloak-scim-outbound/tree/6514623fa4a143dcdf8d9b8af9e7bf581c7b3fc2) | 1.2.0, built from source |
| [Home IdP Discovery](https://github.com/sventorben/keycloak-home-idp-discovery/releases/tag/v26.2.2) | v26.2.2 |
| [privacyIDEA](https://github.com/privacyidea/keycloak-provider/releases/tag/v1.8.0) | v1.8.0 |
| [Bulk Groups](bulk/BulkGroups.java) | Compiled with JDK 21 against the same Keycloak release |

## Independent group grants

The listener runs in the `homelab` realm by default. Set `HOMELAB_BULK_REALM` to change it. Follow [the migration and fresh installation instructions](https://github.com/rdehne1607/homelab-helm/blob/feature/homepage-native-scim/docs/browser-sso.md) to initialize the reviewed source IDs, service IDs and existing ownership records before enabling `homelab-bulk-groups` in realm events.

Bulk membership is independent for All Users and All Admins. Only enabled federated users receive grants. The listener preserves pre-existing manual memberships and dispatches membership changes to the enabled SCIM outbound listener. Restore the Keycloak database on migration to preserve ownership. The application administrator worker runs separately in Kubernetes.

To run the isolated integration test with disposable PostgreSQL, LDAP and SCIM fixtures, use Docker and Python with requests installed.

```sh
mvn dependency:get -Dartifact=com.unboundid:unboundid-ldapsdk:7.0.7
python3 bulk/smoke.py ghcr.io/rdehne1607/keycloak:26.8.3-2
```

## Deployment

Start with `start --optimized` as the container arguments. Supply the database connection, hostname, TLS or trusted reverse proxy settings, and bootstrap credentials at runtime. Configure user federation, authentication flows and SCIM destinations per realm. Installing providers alone does not activate them. Keep secrets and realm exports out of the build context.

The release was exercised with Samba AD over LDAPS and a privacyIDEA second factor. The offline smoke test needs neither service. For upstream source and licensing, see each provider above and [Keycloak](https://github.com/keycloak/keycloak/tree/26.8.3).
