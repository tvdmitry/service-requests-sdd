import json, os, pathlib, subprocess, uuid
from datetime import datetime, timedelta, timezone
from urllib.error import HTTPError
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request

root = pathlib.Path(os.environ['T10_WORK'])
compose = ['docker','compose','-f','compose.yaml','-f','compose.checks.yaml','--env-file','.env.example','--project-name','service-requests-t10-ui-2f28eb61']
address = subprocess.check_output(compose + ['port','app','8080'], text=True).strip()
assert address.startswith('127.0.0.1:')

def actor(username):
    client = build_opener(ProxyHandler({}), HTTPCookieProcessor())
    def api(path, body=None, expected=200):
        data = json.dumps(body).encode() if body is not None else None
        headers = {} if body is None else {'Content-Type':'application/json','X-CSRF-Token':api('/api/auth/csrf')['token'],'Idempotency-Key':str(uuid.uuid4())}
        try:
            with client.open(Request('http://' + address + path, data=data, headers=headers), timeout=12) as response:
                status, result = response.status, json.load(response)
        except HTTPError as error:
            status, result = error.code, json.load(error)
        assert status == expected, (path, status, result.get('code'), result.get('fieldErrors'))
        return result
    api('/api/auth/login', {'username':username,'password':'Demo-T02-2026!'})
    return api

modes = {'requester':'REQUESTER','requester.other':'REQUESTER','executor.it':'EXECUTOR','executor.it.second':'EXECUTOR','executor.transport':'EXECUTOR','manager.it':'SERVICE_MANAGER','manager.transport':'SERVICE_MANAGER','org.manager':'ORG_MANAGER'}
clients = {name:actor(name) for name in modes}
for name, role in modes.items():
    me = clients[name]('/api/me')
    assert me['id'] and me['role'] == role
    print('demo-login', name, role, 'PASS')
requester = clients['requester']
manager = clients['manager.it']
executor = clients['executor.it']
director = clients['org.manager']
created = requester('/api/requests', {'projectId':'00000000-0000-4000-8000-000000000101','serviceCode':'IT_SUPPORT','description':'T10 24H isolated fixture','requestedDueAt':(datetime.now(timezone.utc)+timedelta(minutes=30)).isoformat(timespec='milliseconds').replace('+00:00','Z'),'details':{'issueType':'ACCESS','locationOrSystem':'Demo environment','impact':'T10 timing fixture'}}, 201)
request_id = str(uuid.UUID(created['requestId']))
path = '/api/requests/' + request_id
manager(path + '/actions/assign', {'expectedVersion':1,'assigneeId':'00000000-0000-4000-8000-000000000003'})
result = executor(path + '/actions/submit_result', {'expectedVersion':2,'text':'T10 verified result'})
card = requester(path)
assert card['status'] == 'WAITING_ACCEPTANCE' and not card['acceptanceOver24h'] and card['terminalAt'] is None
print('before boundary', card['status'], card['acceptanceOver24h'], card['version'], result['entityId'])

# Move this isolated fixture and its audit times only. The server and OS clocks stay unchanged.
shift = f"""BEGIN;
UPDATE service_requests.requests SET created_at=created_at-interval '26 hours', requested_due_at=requested_due_at-interval '26 hours' WHERE id='{request_id}' AND status='WAITING_ACCEPTANCE';
UPDATE service_requests.result_revisions SET submitted_at=submitted_at-interval '26 hours' WHERE request_id='{request_id}';
UPDATE service_requests.request_events SET occurred_at=occurred_at-interval '26 hours' WHERE request_id='{request_id}';
COMMIT;"""
print(subprocess.check_output(compose + ['exec','-T','db','psql','-XAt','-v','ON_ERROR_STOP=1','-U','service_requests','-d','service_requests','-c',shift],text=True).strip())
card = requester(path)
assert card['status'] == 'WAITING_ACCEPTANCE' and card['acceptanceOver24h'] and card['terminalAt'] is None and card['openLate']
assert card['result']['id'] == result['entityId'] and card['version'] == 3
history = requester(path + '/history')
assert [event['type'] for event in history['items']] == ['CREATED','ASSIGNED','RESULT_SUBMITTED']
assert director(path)['availableActions'] == []
clients['requester.other'](path, expected=404)
print('after boundary', card['status'], card['acceptanceOver24h'], card['openLate'], card['terminalAt'], card['version'], [event['type'] for event in history['items']])
(root/'aged-fixture.json').write_text(json.dumps({'address':address,'id':request_id,'resultId':result['entityId']}), encoding='utf-8')
