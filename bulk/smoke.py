from pathlib import Path
import requests,subprocess as sp,secrets,time,os,uuid,sys
def docker(*a,**kw):return sp.check_output(['docker',*a],text=True,**kw).strip()
prefix='kc-bulk-test-'+secrets.token_hex(5)
pg=prefix+'-postgres'
pw=secrets.token_urlsafe(32)
os.environ.update(POSTGRES_PASSWORD=pw,KC_DB_PASSWORD=pw,KC_BOOTSTRAP_ADMIN_PASSWORD=secrets.token_urlsafe(32))
network=docker('network','create',prefix)
ids=[]
try:
 target=prefix+'-scim'
 ids.append(docker('run','-d','--network',prefix,'--name',target,'python:3.13-alpine',
                   'python','-c',Path(__file__).with_name('test_target.py').read_text()))
 ldap=prefix+'-ldap'
 sdk=Path.home()/'.m2/repository/com/unboundid/unboundid-ldapsdk/7.0.7/unboundid-ldapsdk-7.0.7.jar'
 ids.append(docker('create','--network',prefix,'--name',ldap,'--entrypoint','java',sys.argv[1],'-cp',
                   '/tmp/sdk.jar','com.unboundid.ldap.listener.InMemoryDirectoryServerTool',
                   '-b','dc=example,dc=test','-p','1389','-l','/tmp/seed.ldif'))
 docker('cp',str(sdk),ldap+':/tmp/sdk.jar')
 docker('cp',str(Path(__file__).with_name('example.ldif')),ldap+':/tmp/seed.ldif')
 docker('start',ldap)
 ids.append(docker('run','-d','--network',prefix,'--name',pg,'-e','POSTGRES_PASSWORD','postgres:17-bookworm'))
 ids.append(docker('run','-d','--network',prefix,'--name',prefix,'-p','127.0.0.1::8080','-e','KC_DB_URL=jdbc:postgresql://'+pg+':5432/postgres','-e','KC_DB_USERNAME=postgres','-e','KC_DB_PASSWORD','-e','KC_BOOTSTRAP_ADMIN_USERNAME=operator','-e','KC_BOOTSTRAP_ADMIN_PASSWORD',sys.argv[1],'start','--optimized','--hostname-strict=false','--http-enabled=true'))
 origin='http://'+docker('port',prefix,'8080/tcp')
 s=requests.Session();s.trust_env=False
 for _ in range(70):
  if docker('inspect','--format','{{.State.Running}}',prefix)!='true':raise RuntimeError('smoke server stopped')
  try:
   if s.get(origin+'/realms/master',timeout=3).ok:break
  except requests.RequestException:pass
  time.sleep(1)
 def login():
  res=s.post(origin+'/realms/master/protocol/openid-connect/token',data=dict(client_id='admin-cli',grant_type='password',username='operator',password=os.environ['KC_BOOTSTRAP_ADMIN_PASSWORD']))
  s.headers['Authorization']='Bearer '+res.json()['access_token']
 login()
 def call(path,method='GET',body=None):
  r=s.request(method,origin+'/admin/realms'+path,json=body,timeout=10)
  if r.status_code>=300:raise ValueError((path,method,r.status_code))
  return r.json() if r.content else None
 call('','POST',dict(realm='homelab',enabled=True))
 def kc(path='',*args):return call('/homelab'+path,*args)
 targets={f'app{x}-{role}' for x in range(23) for role in ('users','admins')}
 for name in ['All Users','All Admins','family',*targets]:kc('/groups','POST',dict(name=name))
 groups={x['name']:x['id'] for x in kc('/groups?max=100')}
 config=dict(enabled='true',vendor='other',connectionUrl='ldap://'+ldap+':1389',usersDn='dc=example,dc=test',
             authType='none',editMode='READ_ONLY',importEnabled='true',usernameLDAPAttribute='uid',
             rdnLDAPAttribute='uid',uuidLDAPAttribute='entryUUID',userObjectClasses='inetOrgPerson',pagination='true')
 kc('/components','POST',dict(name='test-ldap',providerId='ldap',parentId=kc()['id'],
    providerType='org.keycloak.storage.UserStorageProvider',config={k:[v] for k,v in config.items()}))
 user,=kc('/users?username=alice&exact=true')
 sub=user['id']
 assert kc('/users/'+sub)['federationLink']
 path='/users/'+sub+'/groups'
 def join(name): kc(path+'/'+groups[name],'PUT')
 def leave(name): kc(path+'/'+groups[name],'DELETE')
 join('family')
 join('app0-users')
 attrs={'homelab.bulk.version':'1'}
 for ro in ['users','admins']:
  attrs['homelab.bulk.source.'+ro]=groups['All '+ro.title()]
 for group in targets:
  attrs['homelab.bulk.target.'+group]=groups[group]
 kc('','PUT',dict(attributes={**kc()['attributes'],**attrs}))
 opts=dict(enabled='true',priority='50',baseUrl='http://'+target+':8888/scim/v2',token=secrets.token_urlsafe(32),
           filterGroup='absent',syncGroups='true',syncGroupsFilter='app1-admins',userNameStrategy='username',
           fullSyncPeriod='-1',changedSyncPeriod='-1')
 kc('/components','POST',dict(parentId=kc()['id'],name='fixture',providerId='keycloak-scim-outbound',
    providerType='org.keycloak.storage.UserStorageProvider',config={k:[v] for k,v in opts.items()}))
 events=kc('/events/config')
 events['eventsListeners']+=['homelab-bulk-groups','keycloak-scim-outbound']
 kc('/events/config','PUT',events)
 def verify(wanted,owned):
  for _ in range(30):
   time.sleep(1)
   current={x['name'] for x in kc(path+'?max=100')}
   if current==wanted:break
  assert current==wanted,(current-wanted,wanted-current)
  ledger=kc()['attributes'].get('homelab.bulk.owned.'+sub,'')
  assert set(ledger.split(','))-{''}=={groups[n] for n in owned}
  print(len(owned),'automatic memberships verified')
 manual={'family','app0-users'}
 admins={n for n in targets if n.endswith('-admins')}
 join('All Admins')
 verify(manual|admins|{'All Admins'},admins)
 join('All Users')
 verify(manual|targets|{'All Admins','All Users'},targets-manual)
 login()
 leave('All Admins')
 verify(manual|(targets-admins)|{'All Users'},targets-admins-manual)
 leave('All Users')
 verify(manual,set())
 ops=docker('logs',target).splitlines()
 assert ops==['add','remove'],ops
 print('SCIM add and remove verified')
 print('Federated group expansion, independent removal and manual memberships passed')
finally:
 for ident in reversed(ids):docker('rm','-fv',ident)
 docker('network','rm',network)
