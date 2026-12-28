"""在接口设计目录执行 python check.py。只读取本地定义与样例。"""
import json,re
from pathlib import Path
import yaml
from jsonschema import Draft202012Validator, FormatChecker
from openapi_spec_validator import validate
root=Path(__file__).resolve().parent
def read(f):return (root/f).read_text(encoding='utf-8-sig')
api=yaml.safe_load(read('openapi.yaml'))
validate(api)
def resolve(x):
 if '$ref' in x:
  d=api
  for key in x['$ref'][2:].split('/'):d=d[key]
  return d
 return x
def check(s,data,valid=True):
 schema={'components':api['components'],**s}
 errs=list(Draft202012Validator(schema,format_checker=FormatChecker()).iter_errors(data))
 if bool(errs)==valid:raise ValueError((data,[e.message for e in errs]))
ops={}
for path,methods in api['paths'].items():
 for method,op in methods.items():
  key=op['operationId']
  assert key not in ops
  ops[key]=(method.upper(),path,op)
  pp=[resolve(p) for p in op['parameters']]
  assert {p['name'] for p in pp if p['in']=='path'}==set(re.findall(r'{(\w+)}',path))
  if method in ['post','put','patch'] and key!='login':assert any(p['name']=='Idempotency-Key' and p['required'] for p in pp)
  assert 'security' in op and op['x-access']
  if method in ('post','put','patch','delete'):
   assert any(p['name']=='X-CSRF-Token' and p['required'] for p in pp) and '403' in op['responses']
  if op['x-use-case']=='UC-07':
   assert op['security']==([] if op['x-access']=='公开' else [{'cookieAuth':[]}])
  if key in ('login','register','logout','logoutAll','changePassword'):
   success=next(resp for status,resp in op['responses'].items() if status.startswith('2'))
   assert success['headers']['Set-Cookie']['required']
  for p in pp:
   for attr in ('example','default'):
    if attr in p:check(p['schema'],p[attr])
    if attr in p['schema']:check(p['schema'],p['schema'][attr])
  for msg in [op.get('requestBody',{})]+list(op['responses'].values()):
   for media in resolve(msg).get('content',{}).values():
    if 'example' in media:check(media['schema'],media['example'])
    for ex in media.get('examples',{}).values():check(media['schema'],ex['value'])
assert set(i[2]['x-use-case'] for i in ops.values())=={'UC-%02d'%n for n in range(1,10)}
fixtures=json.loads(read('examples/success.json'))
for sample in fixtures:
 m,path,op=ops[sample['operationId']]
 assert sample['method']==m and sample['path']=='/api/v1'+path.format(**sample['path_params'])
 pp=[resolve(p) for p in op['parameters']]
 for where,k in [('path','path_params'),('header','headers'),('query','query')]:
  fields={p['name']:p for p in pp if p['in']==where}
  assert fields.keys()>=sample[k].keys()>={n for n,p in fields.items() if p['required']}
  for n,v in sample[k].items():check(fields[n]['schema'],v)
 if 'requestBody' in op:check(op['requestBody']['content']['application/json']['schema'],sample['body'])
 r=sample['response'];resp=op['responses'][str(r['status'])]
 for name,h in resp['headers'].items():
  if h.get('required'):assert name in r['headers']
  if name in r['headers']:check(h['schema'],r['headers'][name])
 check(resp['content']['application/json']['schema'],r['body'])
 assert r['body']['request_id']==r['headers']['X-Request-Id']==sample['headers']['X-Request-Id']
 if 'Location' in r['headers']:
  assert any('get' in methods and re.fullmatch('/api/v1'+re.sub(r'{[^}]+}','[^/]+',p),r['headers']['Location']) for p,methods in api['paths'].items())
errs=json.loads(read('examples/errors.json'))
for case in errs:
 msg=api['components']['responses']['E'+str(case['status'])]['content']['application/json']
 check(msg['schema'],case['body'])
 assert case['body']['code'] in [x['value']['code'] for x in msg['examples'].values()]
def schema(n):return {'$ref':'#/components/schemas/'+n}
positive={x['operationId']:x for x in fixtures}
get=lambda n:positive[n]['response']['body']
base=positive['submitClaim']['body'];job=positive['startTask']['body']
negative=[
 ('SubmitClaim',dict(base,evidence={'doi':'10.1000/example'})),('SubmitClaim',dict(base,consent=False)),
 ('SubmitClaim',dict(base,applicant_id=base['expected_version'])),('ReviewClaim',dict(expected_version=4,decision='approved',evidence_checked=False)),
 ('ReviewClaim',dict(expected_version=4,decision='rejected',evidence_checked=False,reason='不足')),
 ('CreateTask',dict(job,mode='file')),('CreateTask',dict(job,mode='incremental')),
 ('TaskReceipt',dict(get('startTask'),retry_count=4)),('SearchPage',dict(get('search'),page_size=101)),
 ('SearchPage',dict(get('search'),entity_type='institution')),('Publication',dict(expected_version=1,review_status='rejected',visibility='public',reason='示例')),
 ('NewSource',dict(source_name='测试',endpoint='test',enabled=True,min_interval_ms=1000,license_note='样例'))]
negative.extend([
 ('ManualDelivery',dict(channel='email',expected_attempt_no=3,reason='渠道恢复')),
 ('SubmitClaim',{k:v for k,v in base.items() if k!='expected_draft_version'}),
 ('ReviewClaim',dict(expected_version=4,decision='rejected',evidence_checked=False,reason='         短')),
 ('TaskDetail',dict(get('getTask'),state='success',finished_at=get('getTask')['updated_at'])),
])
reg=positive['register']['body']
negative.extend([
 ('Registration',dict(reg,roles=['admin'])),('Registration',dict(reg,managed_portal_id=reg['login_name'])),
 ('Registration',dict(reg,password='short')),('Registration',dict(reg,login_name='abc')),
 ('Registration',dict(reg,login_name='a'*33)),('Registration',dict(reg,password='x'*129)),
 ('EditProfile',dict(expected_version=1,roles=['reviewer'])),('EditProfile',dict(expected_version=1)),
 ('AccountAccess',dict(expected_version=1,roles=[])),('AccountAccess',dict(enabled=False)),
 ('NewSession',dict(get('login'),password='sensitive')),('NewSession',dict(get('register'),access_token='secret'))])
cookie=api['components']['securitySchemes']['cookieAuth']
assert cookie['in']=='cookie' and cookie['name']=='__Host-sf_session'
for name,case in negative:check(schema(name),case,False)
check(schema('ReviewClaim'),dict(expected_version=4,decision='rejected',evidence_checked=False,
                                 reason='  证据不足，需要重新核实  '))
assert ops['candidates'][2]['x-access']==ops['matchDetail'][2]['x-access']=='审核人或管理员'
assert all(status in ops['matchDetail'][2]['responses'] for status in ('401','403','404'))
match_id='00000000-0000-4000-8000-000000000054'
left_id='00000000-0000-4000-8000-000000000055'
right_id='00000000-0000-4000-8000-000000000056'
candidate=dict(candidate_id=match_id,entity_type='scholar',left_id=left_id,right_id=right_id,
               score=0.85,algorithm_version='match-v1',decision='pending',evidence_level='conflict')
left_original=dict(object_id=left_id,kind='scholar',label='张明',version=2,
                   identifiers=[dict(type='orcid',value='0000-0002-1825-0097')],authors=[],institutions=[],affiliations=[])
right_original=dict(object_id=right_id,kind='scholar',label='张明',version=3,
                    identifiers=[dict(type='orcid',value='0000-0001-5109-3700')],authors=[],institutions=[],affiliations=[])
match_detail=dict(request_id=match_id,schema_version='1.0',candidate=candidate,
                  left_label='张明',right_label='张明',left_original=left_original,
                  right_original=right_original,missing_left=['COAUTHOR'],missing_right=[],
                  evidence_summary='同名，但 ORCID 冲突，等待人工核实。',
                  feature_scores=[dict(feature='NAME',score=1),dict(feature='ORCID',score=0)],
                  left_version=2,right_version=3,conflicts=['ORCID'])
check(schema('MatchDetail'),match_detail)
check(schema('Candidates'),dict(request_id=match_id,schema_version='1.0',items=[candidate],
                                total=1,page=1,page_size=20,has_next=False))
check(schema('MatchDetail'),{k:v for k,v in match_detail.items() if k!='right_original'},False)
check(schema('MatchDetail'),dict(match_detail,left_original=dict(left_original,raw_ref='private-object')),False)
for n in [0,101]:check(api['components']['parameters']['Size']['schema'],n,False)
cnt=get('getTask')['counts']
assert cnt['processed_count']==sum(cnt[k+'_count'] for k in ('accepted','rejected','duplicate','held'))
recovery=json.loads(read('examples/transitions.json'))
for event in recovery:
 op=ops[event['operationId']][2]
 msg=resolve(op['responses'][str(event['status'])])
 check(msg['content']['application/json']['schema'],event['body'])
assert recovery[0]['body']['version']==recovery[1]['body']['current_version']==5
assert recovery[2]['body']['counts']['processed_count']==recovery[3]['body']['counts']['processed_count']==180
assert recovery[2]['body']['counts']['sync_pending']==5 and recovery[3]['body']['counts']['sync_pending']==0
assert not recovery[4]['body']['items'] and recovery[4]['body']['has_next']
print(f"OpenAPI {api['openapi']}  {len(ops)} operations, {len(fixtures)+2} successes, {len(errs)} errors, {len(negative)+4} invalid samples rejected, {len(recovery)} transition responses")
