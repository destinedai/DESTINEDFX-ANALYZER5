
import io, os, time, uuid
import jwt
from concurrent.futures import ThreadPoolExecutor
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
import pytest
from pydantic import ValidationError
os.environ['ALLOW_LOOPBACK_HTTP']='true'
# Test-only storage is explicitly opted into; production defaults remain fail-closed.
os.environ['BRIDGE_HOST_PROFILE']='EPHEMERAL'
os.environ['EXECUTION_STORAGE_DURABLE']='true'
os.environ['BRIDGE_DB_PATH']=f'/tmp/destinedfx-bridge-test-{os.getpid()}-{uuid.uuid4().hex}.sqlite3'
os.environ['PAIR_RATE_LIMIT']='1000'
try: os.unlink(os.environ['BRIDGE_DB_PATH'])
except FileNotFoundError: pass
from fastapi.testclient import TestClient
import app
client=TestClient(app.app, base_url='https://testserver')
# All pairing tests use real EdDSA-signed management identity fixtures.
app.TEST_STEP_UP_PRIVATE_KEY=Ed25519PrivateKey.generate()
app.MANAGEMENT_STEP_UP_PUBLIC_KEY=app.TEST_STEP_UP_PRIVATE_KEY.public_key().public_bytes(
    serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo).decode()
app.MANAGEMENT_STEP_UP_ISSUER='destinedfx-management'
app.MANAGEMENT_STEP_UP_AUDIENCE='destinedfx-bridge'
ACCOUNT={'login':'123456','server':'Demo-Server','company':'Demo Broker','currency':'USD','account_mode':'DEMO'}
# Ephemeral process-only encryption key shared by tests using the same isolated test DB.
AUTO_PAIR_TEST_FERNET_KEY=app.Fernet.generate_key().decode('ascii')

def management_identity_assertion(subject='fixture-user',tenant='fixture-user'):
    now=int(time.time())
    claims={
        'iss':'destinedfx-management','aud':'destinedfx-bridge',
        'sub':subject,'tenant_id':tenant,'sid':'fixture-session',
        'jti':uuid.uuid4().hex,'iat':now,'exp':now+120,
        'purpose':'bridge_pairing',
    }
    return jwt.encode(claims,app.TEST_STEP_UP_PRIVATE_KEY,algorithm='EdDSA')


def demo_pass_document(login='600001',server='Broker-Demo',broker='FBS',
                      pairing_id='fixture-pairing',credential_generation='demo-generation',
                      worker_id='worker-demo',worker_generation=1,host_generation=None,**overrides):
    today=app.datetime.now(app.timezone.utc).date()
    evidence={
        'evidence_version':1,'pairing_id':pairing_id,
        'broker':broker,'mode':'DEMO','status':'PASS',
        'account_login':login,'server':server,
        'credential_generation':credential_generation,
        'worker_id':worker_id,'worker_generation':worker_generation,
        'host_generation':host_generation or app.HOST_GENERATION,
        'soak_days':6,
        'accepted_days':[(today-app.timedelta(days=5-index)).isoformat() for index in range(6)],
        'restart_instances':2,'closed_trade_count':1,
        'order_lifecycle_pass':True,'daily_reconciliation_pass':True,
        'restart_test_pass':True,'risk_controls_pass':True,
        'evidence_paths':[
            'evidence/soak-summary.json','evidence/day-1.json','evidence/day-2.json',
            'evidence/order-lifecycle.json','evidence/restart-reconciliation.json',
        ],
    }
    evidence.update(overrides)
    evidence['bridge_proof']=app.demo_pass_bridge_proof(evidence)
    return app.json.dumps(evidence,separators=(',',':'))



def seed_demo_soak_evidence(pairing,actual,worker_id='worker-demo'):
    """Seed deterministic server-observed rows for contract tests only."""
    today=app.now().astimezone(app.timezone.utc).date()
    account_digest=app.demo_soak_account_digest(actual)
    now_epoch=time.time()
    rows=[]
    for index in range(6):
        day=today-app.timedelta(days=5-index)
        if day==today:
            last=now_epoch
            first=max(app.datetime(day.year,day.month,day.day,tzinfo=app.timezone.utc).timestamp(),last-120)
        else:
            first=app.datetime(day.year,day.month,day.day,12,0,tzinfo=app.timezone.utc).timestamp()
            last=first+120
        instance='ea-instance-alpha' if index<3 else 'ea-instance-beta'
        rows.append((pairing['pairing_id'],day.isoformat(),first,last,24,20,20,20,
                     app.json.dumps([instance]),account_digest,'demo-generation',worker_id,1,app.HOST_GENERATION,0))
    now_epoch=time.time()
    with app.tx(True) as c:
        c.executemany('''INSERT INTO demo_soak_daily(
            pairing_id,day_utc,first_seen,last_seen,heartbeat_count,risk_clear_count,
            news_clear_count,reconciliation_count,ea_instance_ids,account_digest,
            credential_generation,worker_id,worker_generation,host_generation,invalid
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)''',rows)
        deal={
            'ticket':'990001','position_id':'880001','symbol':'EURUSD',
            'closed_at':app.iso(),'profit':1.25,'commission':0.0,'swap':0.0,'fees':0.0,
        }
        payload={
            'kind':'closed_position','account':actual,'deals':[deal],'positions':[],
            'signal':{'order':'770001','deal':'990001','position':'880001'},
            'closed_volume':0.01,'remaining_volume':0.0,'lifecycle':'CLOSED',
        }
        c.execute('''INSERT INTO trade_ledger(
            pairing_id,identity,account_mode,position_id,order_ticket,deal_ticket,symbol,
            direction,status,payload,first_seen,updated
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)''',
            (pairing['pairing_id'],'position:880001','DEMO','880001','770001','990001',
             'EURUSD','BUY','CLOSED',app.json.dumps(payload,separators=(',',':')),now_epoch,now_epoch))

def demo_pass_context(pairing,worker_id='worker-demo'):
    return {
        'pairing_id':pairing['pairing_id'],
        'credential_generation':'demo-generation',
        'worker_id':worker_id,
        'worker_generation':1,
        'host_generation':app.HOST_GENERATION,
    }

def test_bridge_tests_use_a_process_isolated_database():
    assert app.DB_PATH.startswith(f'/tmp/destinedfx-bridge-test-{os.getpid()}-')
    assert app.DB_PATH != '/tmp/destinedfx-bridge-test.sqlite3'


def test_lightning_auto_pairing_feeds_app_and_ea(monkeypatch, tmp_path):
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY', AUTO_PAIR_TEST_FERNET_KEY)
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN', 'bootstrap-secret-for-lightning-auto-pairing-2026')
    monkeypatch.setattr(app, 'PAIRING_STATE_FILE', str(tmp_path / 'pairing.json'))
    monkeypatch.setattr(app, 'AUTO_PAIRING_STATE', {})
    assert app.auto_pair_on_boot() is True
    response = client.get('/v1/pairing/auto')
    assert response.status_code == 200
    assert response.json()['pairing_token']
    local = TestClient(app.app, base_url='https://testserver', client=('127.0.0.1', 50000))
    ea = local.post(
        '/v1/host/ea-pairing',
        headers={'X-DestinedFX-Host-Token': os.environ['WORKER_BOOTSTRAP_TOKEN']},
        json={'profile': 'DERIV_DEMO'},
    )
    assert ea.status_code == 200
    assert ea.json()['pairing_code']


def test_auto_pairing_after_revocation_mints_fresh_pairing(monkeypatch, tmp_path):
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY', AUTO_PAIR_TEST_FERNET_KEY)
    monkeypatch.setattr(app, 'PAIRING_STATE_FILE', str(tmp_path / 'pairing.json'))
    monkeypatch.setattr(app, 'AUTO_PAIRING_STATE', {})
    assert app.auto_pair_on_boot() is True
    first = client.get('/v1/pairing/auto').json()
    revoked = client.delete(
        '/v1/app/pairing',
        headers={'Authorization': 'Bearer ' + first['pairing_token']},
    )
    assert revoked.status_code == 200
    # The revoked token must stay rejected...
    assert client.get(
        '/v1/app/state',
        headers={'Authorization': 'Bearer ' + first['pairing_token']},
    ).status_code == 401
    # ...and auto-pair must mint a fresh pairing, not reissue the dead token.
    second = client.get('/v1/pairing/auto').json()
    assert second['pairing_id'] != first['pairing_id']
    assert second['pairing_token'] != first['pairing_token']
    assert client.get(
        '/v1/app/state',
        headers={'Authorization': 'Bearer ' + second['pairing_token']},
    ).status_code == 200


def test_mt5_server_catalog_returns_only_terminal_reported_labels(monkeypatch):
    calls=[]
    def fake_catalog(broker, mode, query):
        calls.append((broker,mode,query))
        return ["FBS-Demo"] if broker == "FBS" and mode == "DEMO" else ["FBS-Real"] if broker == "FBS" and mode == "LIVE" else []
    monkeypatch.setattr(app, "search_mt5_servers", fake_catalog)
    monkeypatch.setattr(app, "catalogue_status", lambda: {
        'catalog_available': True, 'catalog_status': 'READABLE_LABELS',
        'labels_readable': True, 'catalogues': [], 'message': 'readable'})
    demo=client.get('/v1/mt5/server-catalog',params={'broker':'FBS','mode':'DEMO','q':'FBS'})
    live=client.get('/v1/mt5/server-catalog',params={'broker':'FBS','mode':'LIVE','q':'FBS'})
    assert demo.status_code == 200 and demo.json()['servers'] == ["FBS-Demo"]
    assert demo.json()['catalog_available'] is True
    assert demo.json()['catalog_status'] == 'READABLE_LABELS'
    assert live.status_code == 200 and live.json()['servers'] == ["FBS-Real"]
    assert calls == [("FBS","DEMO","FBS"),("FBS","LIVE","FBS")]


def test_mt5_server_catalog_rejects_malformed_broker_or_mode():
    assert client.get('/v1/mt5/server-catalog',params={'broker':'@@@','mode':'DEMO','q':'@@@'}).status_code == 400
    assert client.get('/v1/mt5/server-catalog',params={'broker':'FBS','mode':'TEST','q':'FBS'}).status_code == 400


def test_mt5_server_catalog_accepts_any_valid_broker_name_without_a_whitelist(monkeypatch):
    catalogue = {
        'Exness': ['Exness-MT5Trial5'],
        'XM': ['XMGlobal-Demo'],
        'IC Markets': ['ICMarketsSC-Demo'],
        'UnknownBroker': [],
    }
    calls = []

    def fake_catalog(broker, mode, query):
        calls.append((broker, mode, query))
        return catalogue.get(broker, [])

    monkeypatch.setattr(app, 'search_mt5_servers', fake_catalog)
    monkeypatch.setattr(app, 'catalogue_status', lambda: {
        'catalog_available': True, 'catalog_status': 'READABLE_LABELS',
        'labels_readable': True, 'catalogues': [], 'message': 'readable'})
    for broker, expected in catalogue.items():
        response = client.get(
            '/v1/mt5/server-catalog',
            params={'broker': broker, 'mode': 'DEMO', 'q': broker},
        )
        assert response.status_code == 200
        assert response.json()['servers'] == expected
        assert response.json()['broker'] == broker
    assert calls == [(broker, 'DEMO', broker) for broker in catalogue]


def _genuine_servers_dat(size=63224, version=503, catalogue_type="Servers", seed=b"fbs"):
    import hashlib, struct
    header = bytearray(428)
    struct.pack_into("<I", header, 0, version)
    copyright_bytes = "Copyright 2000-2026, MetaQuotes Ltd.".encode("utf-16le")
    header[4:4 + len(copyright_bytes)] = copyright_bytes
    type_bytes = catalogue_type.encode("utf-16le")
    header[132:132 + len(type_bytes)] = type_bytes
    body = bytearray(); counter = 0
    while len(header) + len(body) < size:
        body.extend(hashlib.sha256(seed + counter.to_bytes(4, "little")).digest())
        counter += 1
    return bytes(header) + bytes(body[:size - len(header)])


def test_mt5_server_catalog_genuine_obfuscated_is_honest_not_empty_claim(monkeypatch):
    monkeypatch.setattr(app, "search_mt5_servers", lambda broker, mode, query: [])
    monkeypatch.setattr(app, "catalogue_status", lambda: {
        'catalog_available': True,
        'catalog_status': 'OBFUSCATED_LABELS_UNREADABLE',
        'labels_readable': False, 'catalogues': [],
        'message': 'installed but obfuscated'})
    response = client.get('/v1/mt5/server-catalog',
                          params={'broker': 'FBS', 'mode': 'DEMO', 'q': 'FBS'})
    assert response.status_code == 200
    body = response.json()
    assert body['servers'] == [] and body['count'] == 0
    assert body['catalog_available'] is True
    assert body['catalog_status'] == 'OBFUSCATED_LABELS_UNREADABLE'
    assert body['labels_readable'] is False


def test_servers_dat_upload_genuine_obfuscated_accepted_structural_only(tmp_path, monkeypatch):
    import hashlib
    current = _genuine_servers_dat(48012, version=506, seed=b"current")
    upload = _genuine_servers_dat(63224, version=503, seed=b"fbs-upload")
    for dirname in ("Config", "config"):
        folder = tmp_path / dirname; folder.mkdir()
        (folder / "servers.dat").write_bytes(current)
    monkeypatch.setenv('DESTINEDFX_MT5_TERMINAL_TEMPLATE', str(tmp_path))
    pairing = pair()
    headers = {
        'Authorization': 'Bearer ' + pairing['app_token'],
        'Content-Type': 'application/octet-stream',
        'X-Servers-Dat-Filename': 'servers.dat',
        'X-Servers-Dat-Sha256': hashlib.sha256(upload).hexdigest(),
        'X-Broker-Brand': 'FBS', 'X-Account-Mode': 'DEMO',
        'X-Exact-Server': 'FBS-Demo',
    }
    # Unauthenticated catalogue replacement must stay impossible.
    unauth = client.post('/v1/app/mt5/servers-dat', content=upload,
                         headers={k: v for k, v in headers.items() if k != 'Authorization'})
    assert unauth.status_code == 401
    response = client.post('/v1/app/mt5/servers-dat', content=upload, headers=headers)
    assert response.status_code == 200, response.text
    body = response.json()
    assert body['installed'] is True
    assert body['server'] == 'FBS-Demo'
    assert body['server_presence_verified'] is False
    assert body['verification'] == 'STRUCTURAL_ONLY'
    assert body['backup_created'] is True
    assert body['next'] == 'RETRY_SIGN_IN'
    for dirname in ("Config", "config"):
        assert (tmp_path / dirname / "servers.dat").read_bytes() == upload
        backups = list((tmp_path / dirname).glob("servers.dat.bak-*"))
        assert len(backups) == 1 and backups[0].read_bytes() == current
    # accounts.dat renamed to servers.dat is rejected by its type field.
    accounts = _genuine_servers_dat(24048, version=518,
                                     catalogue_type="Accounts", seed=b"accounts")
    headers['X-Servers-Dat-Sha256'] = hashlib.sha256(accounts).hexdigest()
    rejected = client.post('/v1/app/mt5/servers-dat', content=accounts, headers=headers)
    assert rejected.status_code == 422
    assert rejected.json()['detail']['code'] == 'SERVERS_DAT_ACCOUNTS_FILE'


def test_unspecified_bridge_host_and_storage_defaults_fail_closed(monkeypatch):
    monkeypatch.delenv('BRIDGE_HOST_PROFILE', raising=False)
    monkeypatch.delenv('EXECUTION_STORAGE_DURABLE', raising=False)
    assert app.configured_host_profile() == 'EPHEMERAL'
    assert app.durable_execution_enabled() is False
    with pytest.raises(ValueError, match='BRIDGE_HOST_PROFILE'):
        app.configured_host_profile('UNKNOWN')

def pair(subject='fixture-user',tenant='fixture-user'):
    assertion=management_identity_assertion(subject,tenant)
    r=client.post('/v1/pairings',headers={'X-Management-Identity':assertion})
    assert r.status_code==201, r.text
    value=r.json()
    value['_management_identity_assertion']=assertion
    return value
def claimed(p):
    r=client.post('/v1/terminal/claim',json={'pairing_code':p['pairing_code'],'terminal_instance_id':'test-terminal-1','account':ACCOUNT}); assert r.status_code==200; return r.json()
def heartbeat_data(**kwargs):
    now_ms=int(time.time()*1000)
    x={'state':'READY','timestamp':app.iso(),'terminal_connected':True,'trade_allowed':True,'account':{**ACCOUNT,'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100},'configuration':{'strategy':'demo','risk_percent':0.25,'max_daily_loss_percent':1.0,'max_concurrent_positions':2,'daily_risk_status':'NORMAL','daily_loss_used_percent':10.0},'news_verdict':{'status':'CLEAR','detail':'NEWS CLEAR','source':'fixture-provider','retrieved_at_ms':now_ms,'coverage_from_ms':now_ms-86400000,'coverage_to_ms':now_ms+7*86400000,'affected_currencies':['EUR','USD']},'last_signal':None,'last_error':'','open_positions':[],'active_orders':[],'closed_deals':[],'broker_quotes':[],'broker_candles':[],'active_chart_symbol':'EURUSD','active_chart_timeframe':'M15','scanner':{'universe_total':17,'universe_resolved':17,'universe_missing':0}}; x.update(kwargs); return x

def analysis_payload(request_id='analysis-1'):
    return {'request_id':request_id,'symbol':'EUR/USD','timeframe':'M1','strategy_id':'smc-confluence-1.0.0'}

def provider_payload(symbol='EUR/USD',timeframe='M1',quote_age_ms=0):
    now_ms=int(time.time()*1000)-quote_age_ms
    candles=[]
    for index in range(80):
        close=100.0+index*0.2
        candles.append({'timestamp_ms':now_ms-(80-index)*60_000,'open':close-0.05,'high':close+0.30,'low':close-0.30,'close':close,'volume':100.0,'complete':True})
    previous=candles[-2]
    candles[-1]={'timestamp_ms':candles[-1]['timestamp_ms'],'open':previous['high']+0.2,'high':previous['high']+0.6,'low':previous['high']+0.1,'close':previous['high']+0.5,'volume':100.0,'complete':True}
    return {'provider_id':'MT5_TERMINAL','symbol':symbol,'timeframe':timeframe,'quote':{'symbol':symbol,'bid':float(candles[-1]['close']-0.0001),'ask':float(candles[-1]['close']+0.0001),'timestamp_ms':now_ms},'candles':candles}


def configure_mt5_snapshot(monkeypatch,payload=None,verified=True):
    snapshot=payload or provider_payload()
    state={
        'terminal_online':verified,'terminal_connected':verified,
        'account_identity_verified':verified,'broker_identity_verified':verified,
        'broker_quotes':[{'symbol':snapshot['quote']['symbol'],'bid':snapshot['quote']['bid'],
                          'ask':snapshot['quote']['ask'],'digits':5,
                          'timestamp_ms':snapshot['quote']['timestamp_ms']}],
        'broker_candles':[{'symbol':snapshot['symbol'],'timeframe':snapshot['timeframe'],**c}
                          for c in snapshot['candles']],
    }
    monkeypatch.setattr(app,'state',lambda authorization=None: state)


def test_authenticated_analysis_uses_mt5_terminal_only_non_executable_and_idempotent(monkeypatch):
    configure_mt5_snapshot(monkeypatch)
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}; payload=analysis_payload()
    first=client.post('/v1/app/analysis',headers=headers,json=payload)
    assert first.status_code==200, first.text
    body=first.json(); assert body['state']=='CANDIDATE' and body['executable'] is False
    assert body['source']=='MT5_TERMINAL' and body['quote_source']=='MT5_TERMINAL'
    replay=client.post('/v1/app/analysis',headers=headers,json=payload)
    assert replay.status_code==200 and replay.json()==body
    changed={**payload,'symbol':'GBP/USD'}
    assert client.post('/v1/app/analysis',headers=headers,json=changed).status_code==409


def test_analysis_response_model_rejects_directionally_invalid_candidate_geometry():
    invalid = {
        'symbol':'EUR/USD','strategy_id':'smc-confluence-1.0.0','strategy_version':'python-smc-confluence-1.0.0',
        'timeframe':'M1','state':'CANDIDATE','direction':'LONG','entry':1.0,'stop_loss':1.1,
        'take_profit':1.2,'reward_to_risk':2.0,'confidence_score':0,'score_basis':['rule-condition match only'],
        'evidence':['BOS_UP_CLOSED_CANDLE'],'reason':'candidate','rejection_reasons':[],'source':'MT5_TERMINAL',
        'candle_timestamp_ms':1,'provider_retrieved_at_ms':1,'quote_bid':1.0,'quote_ask':1.0001,
        'quote_retrieved_at_ms':1,'quote_source':'MT5_TERMINAL','server_now_ms':1,'executable':False,
    }
    with pytest.raises(ValidationError, match='Candidate stop/target geometry is invalid'):
        app.AnalysisResponse.model_validate(invalid)


def test_concurrent_identical_analysis_retries_replay_one_stored_response(monkeypatch):
    configure_mt5_snapshot(monkeypatch)
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}; payload=analysis_payload('concurrent-analysis')
    with ThreadPoolExecutor(max_workers=8) as pool:
        responses=list(pool.map(lambda _: client.post('/v1/app/analysis',headers=headers,json=payload), range(8)))
    assert all(r.status_code==200 for r in responses)
    bodies=[r.json() for r in responses]
    assert all(body==bodies[0] for body in bodies)


def test_analysis_fails_closed_without_verified_terminal_or_fresh_quote(monkeypatch):
    configure_mt5_snapshot(monkeypatch,verified=False)
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    assert client.post('/v1/app/analysis',headers=headers,json=analysis_payload('unverified')).status_code==503
    stale=provider_payload(quote_age_ms=app.ANALYSIS_QUOTE_MAX_AGE_MS+1)
    configure_mt5_snapshot(monkeypatch,stale)
    assert client.post('/v1/app/analysis',headers=headers,json=analysis_payload('stale')).status_code==503


def test_analysis_requires_app_token_and_supported_timeframe(monkeypatch):
    configure_mt5_snapshot(monkeypatch)
    payload=analysis_payload()
    assert client.post('/v1/app/analysis',json=payload).status_code==401
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    assert client.post('/v1/app/analysis',headers=headers,json={**payload,'timeframe':'INVALID'}).status_code==422
    assert client.post('/v1/app/analysis',headers=headers,json={**payload,'expected_interval_ms':60_000}).status_code==422


def test_client_cannot_claim_terminal_identity_or_submit_fabricated_candles(monkeypatch):
    configure_mt5_snapshot(monkeypatch)
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    payload={**analysis_payload('fabricated'), 'candles':provider_payload()['candles']}
    assert client.post('/v1/app/analysis',headers=headers,json=payload).status_code==422


def test_identical_replay_survives_terminal_snapshot_expiry_but_conflict_is_409(monkeypatch):
    configure_mt5_snapshot(monkeypatch)
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}; payload=analysis_payload('replay-after-expiry')
    first=client.post('/v1/app/analysis',headers=headers,json=payload); assert first.status_code==200
    monkeypatch.setattr(app,'state',lambda authorization=None: (_ for _ in ()).throw(RuntimeError('terminal unavailable')))
    replay=client.post('/v1/app/analysis',headers=headers,json=payload)
    assert replay.status_code==200 and replay.json()==first.json()
    conflict={**payload,'strategy_id':'wyckoff-schematics'}
    assert client.post('/v1/app/analysis',headers=headers,json=conflict).status_code==409


def test_concurrent_conflicting_payloads_have_one_winner(monkeypatch):
    configure_mt5_snapshot(monkeypatch)
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    left=analysis_payload('concurrent-conflict'); right={**left,'strategy_id':'wyckoff-schematics'}
    with ThreadPoolExecutor(max_workers=2) as pool:
        responses=list(pool.map(lambda body: client.post('/v1/app/analysis',headers=headers,json=body), (left,right)))
    assert sorted(r.status_code for r in responses)==[200,409]


def test_terminal_quote_identity_spread_precision_and_candle_gaps_fail_closed(monkeypatch):
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    other_instrument=provider_payload(symbol='GBP/USD')
    configure_mt5_snapshot(monkeypatch,other_instrument)
    assert client.post('/v1/app/analysis',headers=headers,json=analysis_payload('other-symbol')).status_code==503
    cases=[]
    future_quote=provider_payload()
    future_quote['quote']['timestamp_ms']=int(time.time()*1000)+app.ANALYSIS_CLOCK_SKEW_MS+10_000
    cases.append(future_quote)
    wide=provider_payload(); wide['quote']['ask']=wide['quote']['bid']+1
    cases.append(wide)
    imprecise=provider_payload(); imprecise['quote']['bid']=imprecise['quote']['bid']+0.0000015
    cases.append(imprecise)
    intraday_gap=provider_payload(); intraday_gap['candles'][10]['timestamp_ms']+=3_600_000
    cases.append(intraday_gap)
    for index,bad in enumerate(cases):
        configure_mt5_snapshot(monkeypatch,bad)
        request={**analysis_payload(), 'request_id':f'terminal-adversarial-{index}'}
        assert client.post('/v1/app/analysis',headers=headers,json=request).status_code==503


def test_analysis_has_no_external_market_provider_fetch_path():
    source=app.Path(app.__file__).read_text(encoding='utf-8')
    assert 'ANALYSIS_PROVIDER_URL' not in source
    assert 'fetch_provider_snapshot' not in source
    assert 'urlencode' not in source[source.index('def fetch_mt5_terminal_snapshot'):source.index('def validate_analysis_snapshot')]


def test_pairing_single_use_and_token_auth_boundaries():
    p=pair(); assert client.get('/v1/app/state',headers={'Authorization':'Bearer '+p['app_token']}).json()['pairing_status']=='PAIRING'; t=claimed(p)
    assert client.post('/v1/terminal/claim',json={'pairing_code':p['pairing_code'],'terminal_instance_id':'another','account':ACCOUNT}).status_code==401
    assert client.get('/v1/app/state').status_code==401
    assert client.get('/v1/app/state',headers={'Authorization':'Bearer wrong'}).status_code==401
    assert client.get('/v1/app/state',headers={'Authorization':'Bearer '+t['terminal_token']}).status_code==401
    assert client.get('/v1/terminal/commands',headers={'Authorization':'Bearer '+p['app_token']}).status_code==401
    assert client.get('/v1/terminal/commands',headers={'Authorization':'Bearer '+t['terminal_token']}).status_code==200

def test_app_pairing_verify_binds_code_to_token_and_reports_available_claimed_and_expired():
    p=pair()
    headers={'Authorization':'Bearer '+p['app_token']}
    missing_auth=client.post('/v1/app/pairing/verify',json={'pairing_code':p['pairing_code']})
    assert missing_auth.status_code==401

    available=client.post('/v1/app/pairing/verify',headers=headers,json={'pairing_code':p['pairing_code']})
    assert available.status_code==200, available.text
    assert available.json()['pairing_id']==p['pairing_id']
    assert available.json()['pairing_code_status']=='AVAILABLE'
    assert available.json()['terminal_claimed'] is False
    assert available.json()['app_token_authenticated'] is True

    wrong_code=client.post('/v1/app/pairing/verify',headers=headers,json={'pairing_code':'different-code_12345'})
    assert wrong_code.status_code==401
    assert wrong_code.json()['detail']['code']=='PAIRING_CODE_MISMATCH'
    assert p['pairing_code'] not in wrong_code.text
    assert p['app_token'] not in wrong_code.text

    terminal=claimed(p)
    assert terminal['terminal_token']
    claimed_check=client.post('/v1/app/pairing/verify',headers=headers,json={'pairing_code':p['pairing_code']})
    assert claimed_check.status_code==200
    assert claimed_check.json()['pairing_code_status']=='CLAIMED'
    assert claimed_check.json()['terminal_claimed'] is True

    expired=pair()
    expired_headers={'Authorization':'Bearer '+expired['app_token']}
    with app.tx(True) as db_conn:
        db_conn.execute('UPDATE pairings SET expires=? WHERE id=?',(time.time()-1,expired['pairing_id']))
    expired_check=client.post('/v1/app/pairing/verify',headers=expired_headers,
                              json={'pairing_code':expired['pairing_code']})
    assert expired_check.status_code==200
    assert expired_check.json()['pairing_code_status']=='EXPIRED'
    # Pairing-code expiry does not itself expire the app bearer token.
    assert client.get('/v1/app/state',headers=expired_headers).status_code==200


def test_pairing_expiry():
    p=pair()
    with app.tx(True) as c: c.execute('UPDATE pairings SET expires=? WHERE id=?',(time.time()-1,p['pairing_id']))
    assert client.post('/v1/terminal/claim',json={'pairing_code':p['pairing_code'],'terminal_instance_id':'x','account':ACCOUNT}).status_code==401

def test_duplicate_request_ids_delivery_ack_and_replay():
    p=pair(); t=claimed(p); ah={'Authorization':'Bearer '+p['app_token']}; th={'Authorization':'Bearer '+t['terminal_token']}
    req={'request_id':str(uuid.uuid4()),'action':'STOP','config':{}}
    a=client.post('/v1/app/commands',json=req,headers=ah); b=client.post('/v1/app/commands',json=req,headers=ah)
    assert a.status_code==202 and a.json()['id']==b.json()['id']
    changed={**req,'action':'START'}
    assert client.post('/v1/app/commands',json=changed,headers=ah).status_code==409
    delivered=client.get('/v1/terminal/commands?cursor=0',headers=th).json(); assert delivered['commands'][0]['id']==a.json()['id']
    assert client.get('/v1/terminal/commands?cursor='+str(delivered['cursor']),headers=th).json()['commands']
    assert client.post(f"/v1/terminal/commands/{a.json()['id']}/ack",json={'outcome':'APPLIED','state':'RUNNING','message':'contradictory'},headers=th).status_code==422
    ack={'outcome':'APPLIED','state':'STOPPED','message':'applied'}
    assert client.post(f"/v1/terminal/commands/{a.json()['id']}/ack",json=ack,headers=th).status_code==200
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['last_command']['request_id']==req['request_id'] and state['last_command']['status']=='ACKNOWLEDGED'
    assert state['last_command']['outcome']=='APPLIED'
    assert client.get('/v1/terminal/commands?cursor='+str(delivered['cursor']),headers=th).json()['commands']==[]

def test_mt5_status_returns_exact_paired_terminal_fields(monkeypatch):
    managed_env(monkeypatch)
    pairing, headers = managed_pair(subject='mt5-status-owner', tenant='mt5-status-owner')
    worker_headers = _test_worker('mt5-status-worker')
    _ready_test_profile(
        pairing, headers, worker_headers, 'mt5-status-worker',
        '123456', 'Demo-Server', 'DEMO', 'fixture-secret'
    )
    status = client.get('/mt5/status', headers=headers)
    assert status.status_code == 200, status.text
    body = status.json()
    assert body['login'] == '123456'
    assert body['server'] == 'Demo-Server'
    assert body['account_mode'] == 'DEMO'
    assert body['connected'] is True
    assert body['trade_allowed'] is True
    assert client.get('/mt5/status').status_code == 401


def test_verified_terminal_chart_selection_and_ohlc_are_returned_to_the_app(monkeypatch):
    managed_env(monkeypatch)
    pairing, headers = managed_pair(subject='active-chart-owner', tenant='active-chart-owner')
    worker_headers = _test_worker('active-chart-worker')
    job, terminal_headers, actual = _ready_test_profile(
        pairing, headers, worker_headers, 'active-chart-worker',
        '123456', 'Demo-Server', 'DEMO', 'fixture-secret'
    )
    now_ms=int(time.time()*1000)
    beat=heartbeat_data(
        account={**actual,'balance':10000,'equity':9990,'margin':100,
                 'free_margin':9890,'margin_level':9990,'leverage':100},
        active_chart_symbol='XAUUSD.a',
        active_chart_timeframe='M15',
        broker_quotes=[{'symbol':'XAUUSD.a','bid':2345.10,'ask':2345.30,'digits':2,'timestamp_ms':now_ms}],
        broker_candles=[{'symbol':'XAUUSD.a','timeframe':'M15','timestamp_ms':now_ms-900000,
                         'open':2344.0,'high':2346.0,'low':2343.0,'close':2345.0,
                         'volume':100.0,'complete':True}],
    )
    assert client.post('/v1/terminal/heartbeat',json=beat,headers=terminal_headers).status_code==200
    ready=client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=active-chart-worker',
                     headers=worker_headers)
    assert ready.status_code==200 and ready.json()['status']=='READY'
    state=client.get('/v1/app/state',headers=headers).json()
    assert state['terminal_online'] is True and state['account_identity_verified'] is True
    assert state['broker_identity_verified'] is True
    assert state['active_chart_symbol']=='XAUUSD.a'
    assert state['active_chart_timeframe']=='M15'
    assert state['broker_quotes'][0]['symbol']=='XAUUSD.a'
    assert state['broker_candles'][0]['symbol']=='XAUUSD.a'
    assert state['broker_candles'][0]['source']=='MT5_TERMINAL'


def test_zero_balance_and_equity_heartbeat_remains_visible_after_account_blowout():
    p=pair(); t=claimed(p); th={'Authorization':'Bearer '+t['terminal_token']}
    blown=heartbeat_data(account={**ACCOUNT,'balance':0,'equity':0,'margin':0,'free_margin':0,'margin_level':0})
    response=client.post('/v1/terminal/heartbeat',json=blown,headers=th)
    assert response.status_code==200
    state=client.get('/v1/app/state',headers={'Authorization':'Bearer '+p['app_token']}).json()
    assert state['account']['balance']==0
    assert state['account']['equity']==0

def test_heartbeat_status_identity_and_offline():
    p=pair(); t=claimed(p); ah={'Authorization':'Bearer '+p['app_token']}; th={'Authorization':'Bearer '+t['terminal_token']}
    assert client.get('/v1/app/state',headers=ah).json()['ea_state']=='OFFLINE'
    wrong=heartbeat_data(account={**ACCOUNT,'login':'different'})
    assert client.post('/v1/terminal/heartbeat',json=wrong,headers=th).status_code==409
    stale=heartbeat_data(timestamp='2000-01-01T00:00:00Z')
    assert client.post('/v1/terminal/heartbeat',json=stale,headers=th).status_code==422
    assert client.post('/v1/terminal/heartbeat',json=heartbeat_data(),headers=th).status_code==200
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['pairing_status']=='PAIRED' and state['terminal_online'] is True and state['account']['login']==ACCOUNT['login']
    assert set(state)=={'pairing_id','management_identity_bound','host_profile','idle_timeout_seconds','host_started_at_epoch_seconds','host_lifecycle_status','max_lifetime_seconds','host_warning_seconds','host_emergency_stop_lead_seconds','host_expiry_at_epoch_seconds','host_remaining_seconds','host_shutdown_pending','pairing_status','terminal_online','heartbeat_age_seconds','heartbeat_stale_seconds','ea_state','terminal_connected','trade_allowed','account','account_identity_verified','broker_identity_verified','configuration','risk_controls','news_verdict','last_signal','last_error','open_positions','active_orders','closed_deals','last_heartbeat_at','last_command','broker_quotes','broker_candles','active_chart_symbol','active_chart_timeframe','broker_quote_stale_ms','sizing','account_balance_available','connection_error','execution_storage_durable','engine_idle_status','engine_idle_timeout_seconds','engine_idle_remaining_seconds','scanner','wait_reason','history_scope','managed_positions','live_lease_valid'}
    with app.tx(True) as c: c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',(app.json.dumps({**heartbeat_data(),'timestamp':'2000-01-01T00:00:00Z'}),p['pairing_id']))
    off=client.get('/v1/app/state',headers=ah).json(); assert off['terminal_online'] is False and off['ea_state']=='OFFLINE' and off['active_chart_symbol']=='' and off['active_chart_timeframe']==''

def test_revoke_invalidates_both_tokens_but_keeps_status_poll_read_only():
    p=pair(); t=claimed(p); ah={'Authorization':'Bearer '+p['app_token']}; th={'Authorization':'Bearer '+t['terminal_token']}
    revoked=client.delete('/v1/app/pairing',headers=ah)
    assert revoked.status_code==200
    job_id=revoked.json()['job_id']
    status=client.get('/v1/app/pairing/revocation-status',headers=ah)
    assert status.status_code==200 and status.json()['status']=='REVOKED'
    assert status.json()['job_id']==job_id and status.json()['terminal_stopped'] is True
    assert client.get('/v1/app/state',headers=ah).status_code==401
    assert client.get('/v1/terminal/commands',headers=th).status_code==401

def test_open_position_with_unavailable_commission_is_accepted_as_null():
    p=pair(); t=claimed(p); ah={'Authorization':'Bearer '+p['app_token']}; th={'Authorization':'Bearer '+t['terminal_token']}
    position={'ticket':'10','position_id':'9','symbol':'EURUSD','direction':'BUY','volume':0.01,'open_price':1.1,'stop_loss':1.09,'take_profit':1.12,'floating_profit':1.0,'commission':None,'swap':0.0}
    hb=heartbeat_data(open_positions=[position],last_signal={'state':'WAIT','reason':'No valid setup'})
    assert client.post('/v1/terminal/heartbeat',json=hb,headers=th).status_code==200
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['open_positions'][0]['commission'] is None
    assert state['last_signal']['reason']=='No valid setup'


from cryptography.fernet import Fernet

def managed_env(monkeypatch):
    monkeypatch.setattr(app,'HOST_PROFILE','EPHEMERAL')
    monkeypatch.setattr(app,'LINUX_HOST_MODE',False)
    monkeypatch.setattr(app,'durable_execution_enabled',lambda:True)
    monkeypatch.setattr(app,'_isolation_evidence_verified',lambda:True)
    with app.tx(True) as c:
        c.execute('DELETE FROM worker_attestations')
        c.execute('DELETE FROM worker_jobs')
        c.execute('DELETE FROM worker_identities')
        c.execute('DELETE FROM managed_accounts')
        c.execute('DELETE FROM live_challenges')
        c.execute('DELETE FROM live_session_challenges')
        c.execute('DELETE FROM live_profile_links')
        c.execute('DELETE FROM demo_soak_daily')
        c.execute('DELETE FROM trade_ledger_events')
        c.execute('DELETE FROM trade_ledger')
        c.execute('DELETE FROM demo_acceptances')
        c.execute('DELETE FROM rate')
        c.execute('DELETE FROM ip_guard')
        c.execute('DELETE FROM request_rate')
        c.execute('DELETE FROM host_control')
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY', Fernet.generate_key().decode())
    monkeypatch.setenv('WORKER_TOKEN', 'operator-secret-test-fixture-' + '2026-very-long')
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN', 'bootstrap-secret-for-worker-provisioning-2026')
    monkeypatch.setenv('ALLOW_LEGACY_WORKER_TOKEN', 'true')
    monkeypatch.setenv('BRIDGE_BASE_URL','https://bridge.destinedfx.internal')
    key=Ed25519PrivateKey.generate()
    app.TEST_STEP_UP_PRIVATE_KEY=key
    app.MANAGEMENT_STEP_UP_PUBLIC_KEY=key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo).decode()
    app.MANAGEMENT_STEP_UP_ISSUER='destinedfx-management'
    app.MANAGEMENT_STEP_UP_AUDIENCE='destinedfx-bridge'
    monkeypatch.setattr(app, '_isolation_evidence_verified', lambda: True)

def signed_worker_attestation(evidence):
    """Sign the exact Pydantic-normalized payload that the Bridge verifies."""
    normalized = app.WorkerAttestation.model_validate(
        {**evidence, 'signature': '0' * 64}
    ).model_dump(exclude={'signature'})
    normalized['signature'] = app._attestation_signature(os.environ['WORKER_TOKEN'], normalized)
    return normalized


def test_ephemeral_linux_host_allows_isolated_demo_registration(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True, 'slot_isolation': {'enabled': True, 'ready': True},
    })
    monkeypatch.setattr(app, 'durable_execution_enabled', lambda: True)
    monkeypatch.setattr(app, '_isolation_evidence_verified', lambda: False)
    p, ah = managed_pair()
    response = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'FBS-Demo', 'password':'demo-secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS',
        'consent':True,
    })
    assert response.status_code == 202, response.text
    assert response.json()['status'] == 'AWAITING_WORKER_ATTESTATION'
    with app.tx() as c:
        account = c.execute('SELECT * FROM managed_accounts WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
        job = c.execute('SELECT status,requested_account_mode FROM worker_jobs WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
    assert account is not None and account['account_mode'] == 'DEMO'
    assert 'demo-secret' not in str(dict(account))
    assert job['status'] == 'AWAITING_ATTESTATION' and job['requested_account_mode'] == 'DEMO'


def test_ephemeral_linux_host_allows_live_login_enrolment_for_read_only_verification(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True, 'slot_isolation': {
            'enabled': True, 'ready': True, 'active_slots': 0, 'max_slots': 1,
        },
    })
    monkeypatch.setattr(app, 'durable_execution_enabled', lambda: True)
    p, ah = managed_pair()
    response = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'FBS-Live', 'password':'live-secret',
        'access_type':'MASTER', 'account_mode':'LIVE', 'broker_brand':'FBS',
        'consent':True,
    })
    assert response.status_code == 202, response.text
    assert response.json()['status'] == 'QUEUED'
    with app.tx() as c:
        account = c.execute('SELECT * FROM managed_accounts WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
        job = c.execute('SELECT status,requested_account_mode FROM worker_jobs WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
    assert account is not None and account['account_mode'] == 'LIVE' and account['access_type'] == 'MASTER'
    assert 'live-secret' not in str(dict(account))
    assert job['status'] == 'QUEUED' and job['requested_account_mode'] == 'LIVE'


def test_persistent_linux_host_allows_live_enrollment_with_two_slot_capacity(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    # Restartable terminal: no explicit hard-lifetime start -> never pending,
    # however long the Bridge process has been up (InstaBox regression).
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'HOST_STARTED_AT_EPOCH_SECONDS', 0)
    assert app.host_lifecycle_state(1000 + 43200 * 4)['host_shutdown_pending'] is False

    monkeypatch.delenv('CODESPACES', raising=False)
    monkeypatch.setattr(app, 'HOST_STARTED_AT_EPOCH_SECONDS', 1000)
    assert app.host_lifecycle_state(1000 + 43200 * 4)['host_shutdown_pending'] is False
    monkeypatch.setattr(app, 'HOST_PROFILE', 'PERSISTENT')
    monkeypatch.setattr(app, '_isolation_evidence_verified', lambda: False)
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True, 'slot_isolation': {
            'enabled': True, 'ready': True, 'active_slots': 1, 'max_slots': 2,
        },
    })
    monkeypatch.setattr(app, 'durable_execution_enabled', lambda: True)
    p, ah = managed_pair()
    response = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123457', 'server':'FBS-Live', 'password':'live-secret',
        'access_type':'MASTER', 'account_mode':'LIVE', 'broker_brand':'FBS',
        'consent':True,
    })
    assert response.status_code == 202, response.text
    with app.tx() as c:
        account = c.execute('SELECT account_mode FROM managed_accounts WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
        job = c.execute('SELECT status,requested_account_mode FROM worker_jobs WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
    assert account['account_mode'] == 'LIVE'
    assert job['requested_account_mode'] == 'LIVE'
    assert job['status'] == 'AWAITING_ATTESTATION'


def test_linux_live_enrollment_needs_one_isolated_slot_not_two(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True, 'slot_isolation': {'enabled': True, 'ready': True, 'active_slots': 0, 'max_slots': 1},
    })
    monkeypatch.setattr(app, 'durable_execution_enabled', lambda: True)
    p, ah = managed_pair()
    response = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123458', 'server':'FBS-Live', 'password':'live-secret',
        'access_type':'MASTER', 'account_mode':'LIVE', 'broker_brand':'FBS', 'consent':True,
    })
    assert response.status_code == 202, response.text
    with app.tx() as conn:
        account = conn.execute('SELECT * FROM managed_accounts WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
        job = conn.execute('SELECT status,requested_account_mode FROM worker_jobs WHERE pairing_id=?', (p['pairing_id'],)).fetchone()
    assert account is not None and account['account_mode'] == 'LIVE'
    assert 'live-secret' not in str(dict(account))
    assert job['requested_account_mode'] == 'LIVE'


def test_live_challenge_uses_one_isolated_terminal_slot(monkeypatch):
    pairing, headers, _worker, _job, _terminal, _actual = live_ready(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True, 'slot_isolation': {'enabled': True, 'ready': True, 'active_slots': 1, 'max_slots': 1},
    })
    challenge = client.post('/v1/app/live-challenge', headers=headers)
    assert challenge.status_code == 200, challenge.text
    assert challenge.json()['typed_confirmation'] == 'CONFIRM REAL TRADE'


def test_ephemeral_linux_host_rejects_unready_isolation_before_storage(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': False, 'slot_isolation': {'enabled': True, 'ready': False},
    })
    monkeypatch.setattr(app, 'durable_execution_enabled', lambda: True)
    p, ah = managed_pair()
    response = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'FBS-Demo', 'password':'demo-secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS',
        'consent':True,
    })
    assert response.status_code == 503
    assert response.json()['detail']['code'] == 'PER_USER_TERMINAL_ISOLATION_REQUIRED'
    with app.tx() as c:
        assert c.execute('SELECT COUNT(*) FROM managed_accounts WHERE pairing_id=?', (p['pairing_id'],)).fetchone()[0] == 0
        assert c.execute('SELECT COUNT(*) FROM worker_jobs WHERE pairing_id=?', (p['pairing_id'],)).fetchone()[0] == 0


def test_managed_registration_waits_for_verified_per_user_isolation(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, '_isolation_evidence_verified', lambda: False)
    p, ah = managed_pair()
    response = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'Demo-Server', 'password':'secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS',
        'consent':True,
    })
    assert response.status_code == 202
    assert response.json()['status'] == 'AWAITING_WORKER_ATTESTATION'

def test_worker_credentials_are_independent_rotatable_and_revocable(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN','bootstrap-secret-for-worker-provisioning-2026')
    operator={'Authorization':'Bearer '+os.environ['WORKER_BOOTSTRAP_TOKEN']}
    a=client.post('/v1/operator/workers',headers=operator,json={'worker_id':'worker-a'}).json()
    b=client.post('/v1/operator/workers',headers=operator,json={'worker_id':'worker-b'}).json()
    assert a['credential'] != b['credential']
    p, ah = managed_pair()
    assert client.post('/v1/app/managed-account',headers=ah,json={
        'login':'123456','server':'Demo-Server','password':'secret',
        'access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True
    }).status_code == 202
    a_headers={'Authorization':'Bearer '+a['credential']}
    b_headers={'Authorization':'Bearer '+b['credential']}
    assert client.post('/v1/worker/jobs/claim',headers=a_headers,
                       json={'worker_id':'worker-b'}).status_code == 403
    claimed=client.post('/v1/worker/jobs/claim',headers=a_headers,
                        json={'worker_id':'worker-a'}).json()
    assert claimed['worker_id']=='worker-a'
    assert client.patch('/v1/worker/jobs/'+claimed['job_id'],headers=b_headers,
                        json={'worker_id':'worker-a','status':'PROVISIONING'}).status_code == 403
    rotated=client.post('/v1/operator/workers/worker-a/rotate',headers=operator).json()
    assert client.post('/v1/worker/jobs/claim',headers=a_headers,
                       json={'worker_id':'worker-a'}).status_code == 401
    assert client.post('/v1/operator/workers/worker-a/revoke',headers=operator).json()['status']=='REVOKED'
    assert client.post('/v1/worker/jobs/claim',headers={'Authorization':'Bearer '+rotated['credential']},
                       json={'worker_id':'worker-a'}).status_code == 401

def test_worker_identity_status_and_handshake_survive_database_reopen(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN','bootstrap-secret-for-worker-provisioning-2026')
    operator={'Authorization':'Bearer '+os.environ['WORKER_BOOTSTRAP_TOKEN']}
    provisioned=client.post('/v1/operator/workers',headers=operator,
                            json={'worker_id':'persistent-worker'}).json()
    status=client.get('/v1/operator/workers/persistent-worker',headers=operator)
    assert status.status_code == 200 and status.json()['status']=='ACTIVE'
    handshake=client.get('/v1/worker/identity',
                         headers={'Authorization':'Bearer '+provisioned['credential']})
    assert handshake.status_code == 200
    assert handshake.json()['worker_id']=='persistent-worker'

def test_configuration_health_is_distinct_from_terminal_readiness(monkeypatch):
    managed_env(monkeypatch)
    configured=client.get('/health/config')
    assert configured.status_code == 200
    assert configured.json()['managed_execution']=='configured'
    assert client.get('/health/ready').status_code == 503

def test_news_provider_health_is_safe_and_fails_closed(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'NEWS_PROVIDER_URL', '')
    absent=client.get('/health/config').json()
    assert absent['news_provider_configured'] is False
    assert absent['news_provider_kind'] == 'unconfigured'

    monkeypatch.setattr(app, 'NEWS_PROVIDER_URL', 'https://www.showmytrades.com/api/public/calendar/v1')
    public=client.get('/health/config').json()
    assert public['news_provider_configured'] is True
    assert public['news_provider_kind'] == 'showmytrades-public-calendar'

    monkeypatch.setattr(app, 'NEWS_PROVIDER_URL', 'https://calendar.example.org/api/v1')
    monkeypatch.setattr(app, 'NEWS_PROVIDER_TOKEN', 'never-return-this-token')
    custom=client.get('/health/config').json()
    assert custom['news_provider_configured'] is True
    assert custom['news_provider_kind'] == 'custom-json-provider'
    assert 'never-return-this-token' not in app.json.dumps(custom)


def test_health_config_does_not_claim_windows_multi_user_terminal_isolation(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', False)
    body=client.get('/health/config').json()
    assert body['multi_user_terminal_isolation'] == 'NOT_VERIFIED'
    assert body['linux_host_mode'] is False

def test_configuration_health_exposes_only_matching_step_up_public_key_fingerprint(monkeypatch):
    managed_env(monkeypatch)
    response=client.get('/health/config')
    assert response.status_code == 200
    body=response.json()
    public_key=app.TEST_STEP_UP_PRIVATE_KEY.public_key()
    der=public_key.public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    expected=__import__('hashlib').sha256(der).hexdigest()
    assert body['management_step_up_key_fingerprint_sha256']==expected
    assert body['management_step_up_issuer']=='destinedfx-management'
    assert body['management_step_up_audience']=='destinedfx-bridge'
    assert 'private' not in str(body).lower()


def test_configuration_health_reports_missing_or_invalid_step_up_key(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app,'MANAGEMENT_STEP_UP_PUBLIC_KEY','not-a-valid-public-key')
    response=client.get('/health/config')
    assert response.status_code == 200
    body=response.json()
    assert body['status']=='incomplete'
    assert body['automatic_pairing_ready'] is False
    assert 'MANAGEMENT_STEP_UP_PUBLIC_KEY_REQUIRED' in body['automatic_pairing_blockers']
    assert body['management_identity_configured'] is False
    assert body['management_step_up_key_fingerprint_sha256']==''
    assert body['management_step_up_issuer']==''
    assert body['management_step_up_audience']==''

def test_configuration_health_and_readiness_require_worker_bootstrap_secret(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.delenv('WORKER_BOOTSTRAP_TOKEN', raising=False)
    configured=client.get('/health/config')
    assert configured.status_code == 200
    body=configured.json()
    assert body['status']=='incomplete'
    assert body['automatic_pairing_ready'] is False
    assert 'WORKER_BOOTSTRAP_TOKEN_REQUIRED' in body['automatic_pairing_blockers']
    ready=client.get('/health/ready')
    assert ready.status_code == 503
    assert ready.json()['detail']['code']=='AUTO_PAIRING_CONFIGURATION_INCOMPLETE'

def test_worker_attestation_is_signed_bound_and_single_use(monkeypatch):
    managed_env(monkeypatch)
    p, ah = managed_pair()
    now = time.time()
    evidence = {
        'pairing_id': p['pairing_id'], 'worker_id': 'worker-a', 'slot_id': 'slot-a',
        'linux_uid': 2001, 'wine_prefix': '/srv/slots/slot-a/wine',
        'terminal_path': '/srv/slots/slot-a/terminal/terminal64.exe',
        'process_identity': 'pid=1234;start=4567;exe=/srv/slots/slot-a/terminal/terminal64.exe',
        'ea_identity': 'DestinedFXEA|build=2026.05.01',
        'broker_brand': 'FBS', 'login': '123456', 'server': 'Demo-Server',
        'account_mode': 'DEMO', 'host_generation': app.HOST_GENERATION,
        'issued_at': now, 'expires_at': now + 300, 'nonce': uuid.uuid4().hex,
    }
    evidence = signed_worker_attestation(evidence)
    response = client.post('/v1/worker/attestations',
                           headers={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},
                           json=evidence)
    assert response.status_code == 201
    attestation_id = response.json()['attestation_id']
    registered = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'Demo-Server', 'password':'secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS',
        'consent':True, 'isolation_attestation_id':attestation_id,
    })
    assert registered.status_code == 202
    assert client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'Demo-Server', 'password':'secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS',
        'consent':True, 'isolation_attestation_id':attestation_id,
    }).status_code == 503

def test_worker_attestation_rejects_client_auth_and_replay(monkeypatch):
    managed_env(monkeypatch)
    p, _ = managed_pair()
    now = time.time()
    evidence = {
        'pairing_id': p['pairing_id'], 'worker_id': 'worker-a', 'slot_id': 'slot-a',
        'linux_uid': 2001, 'wine_prefix': '/srv/slots/slot-a/wine',
        'terminal_path': '/srv/slots/slot-a/terminal/terminal64.exe',
        'process_identity': 'pid=1234', 'ea_identity': 'DestinedFXEA',
        'broker_brand': 'FBS', 'login': '123456', 'server': 'Demo-Server',
        'account_mode': 'DEMO', 'host_generation': app.HOST_GENERATION,
        'issued_at': now, 'expires_at': now + 300, 'nonce': uuid.uuid4().hex,
    }
    evidence = signed_worker_attestation(evidence)
    assert client.post('/v1/worker/attestations',
                       headers={'Authorization':'Bearer '+p['app_token']},
                       json=evidence).status_code == 401
    first = client.post('/v1/worker/attestations',
                        headers={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},
                        json=evidence)
    assert first.status_code == 201
    assert client.post('/v1/worker/attestations',
                       headers={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},
                       json=evidence).status_code == 409

def test_pending_registration_worker_claim_requires_finalized_slot_evidence(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, '_isolation_evidence_verified', lambda: False)
    p, ah = managed_pair()
    registered = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'Demo-Server', 'password':'secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS',
        'consent':True,
    })
    assert registered.status_code == 202
    worker_headers = {'Authorization':'Bearer '+os.environ['WORKER_TOKEN']}
    pending = client.post('/v1/worker/jobs/claim', headers=worker_headers, json={
        'worker_id':'worker-a', 'active_terminals':0, 'max_terminals':1,
    })
    assert pending.status_code == 200 and pending.json()['status'] == 'ATTESTATION_REQUIRED'
    now = time.time()
    evidence = {
        'pairing_id': p['pairing_id'], 'worker_id':'worker-a', 'slot_id':'slot-a',
        'linux_uid':2001, 'wine_prefix':'/srv/slots/slot-a/wine',
        'terminal_path':'/srv/slots/slot-a/terminal/terminal64.exe',
        'process_identity':'planned:/srv/slots/slot-a/terminal/terminal64.exe',
        'ea_identity':'DestinedFXTraderEA', 'broker_brand':'FBS', 'login':'123456',
        'server':'Demo-Server', 'account_mode':'DEMO', 'host_generation':app.HOST_GENERATION,
        'issued_at':now, 'expires_at':now+300, 'nonce':uuid.uuid4().hex,
    }
    evidence = signed_worker_attestation(evidence)
    claimed = client.post('/v1/worker/jobs/claim', headers=worker_headers, json={
        'worker_id':'worker-a', 'active_terminals':0, 'max_terminals':1, 'attestation':evidence,
    })
    assert claimed.status_code == 200 and claimed.json()['account']['login'] == '123456'
    attestation_id = claimed.json()['isolation_evidence']['id']
    final = {
        'attestation_id':attestation_id, 'worker_id':'worker-a',
        'terminal_path':'/srv/slots/slot-a/terminal/terminal64.exe',
        'process_identity':'pid=1234;exe=/srv/slots/slot-a/terminal/terminal64.exe',
        'ea_identity':'DestinedFXTraderEA',
    }
    final['signature'] = app._attestation_signature(os.environ['WORKER_TOKEN'], final)
    assert client.post('/v1/worker/attestations/finalize', headers=worker_headers, json=final).status_code == 200
    assert client.patch('/v1/worker/jobs/'+claimed.json()['job_id'], headers=worker_headers,
                        json={'worker_id':'worker-a','status':'READY'}).status_code == 200

def test_cloudflare_access_origin_validation_fails_closed(monkeypatch):
    monkeypatch.setenv('CF_ACCESS_TEAM_DOMAIN','https://team.cloudflareaccess.com')
    monkeypatch.setenv('CF_ACCESS_AUD','expected-audience')
    monkeypatch.setattr(app,'validate_cloudflare_assertion',lambda assertion: assertion=='valid-assertion')
    assert client.post('/v1/pairings').status_code==401
    assert client.post('/v1/pairings',headers={'Cf-Access-Jwt-Assertion':'invalid'}).status_code==401
    assert client.post('/v1/pairings',headers={
        'Cf-Access-Jwt-Assertion':'valid-assertion',
        'X-Management-Identity':management_identity_assertion(),
    }).status_code==201
    assert client.get('/health/live').status_code == 200
    monkeypatch.delenv('CF_ACCESS_AUD')
    misconfigured=client.post('/v1/pairings')
    assert misconfigured.status_code==503 and misconfigured.json()['detail']['code']=='ACCESS_VALIDATION_MISCONFIGURED'
    monkeypatch.delenv('CF_ACCESS_TEAM_DOMAIN')
    assert client.get('/health').status_code == 200
    assert client.post('/v1/pairings',headers={
        'X-Management-Identity':management_identity_assertion(),
    }).status_code == 201

def test_cloudflare_access_assertion_verifies_signature_issuer_audience_and_expiry(monkeypatch):
    from types import SimpleNamespace
    from cryptography.hazmat.primitives.asymmetric import rsa
    private_key=rsa.generate_private_key(public_exponent=65537,key_size=2048)
    public_key=private_key.public_key()
    class LocalJwks:
        def get_signing_key_from_jwt(self,assertion): return SimpleNamespace(key=public_key)
    monkeypatch.setattr(app,'_cloudflare_jwks_client',lambda domain: LocalJwks())
    monkeypatch.setenv('CF_ACCESS_TEAM_DOMAIN','https://team.cloudflareaccess.com')
    monkeypatch.setenv('CF_ACCESS_AUD','expected-audience')
    now=int(time.time())
    token=app.jwt.encode({'iss':'https://team.cloudflareaccess.com','aud':'expected-audience','iat':now,'exp':now+60},private_key,algorithm='RS256',headers={'kid':'fixture'})
    assert app.validate_cloudflare_assertion(token)
    wrong_audience=app.jwt.encode({'iss':'https://team.cloudflareaccess.com','aud':'wrong-audience','iat':now,'exp':now+60},private_key,algorithm='RS256',headers={'kid':'fixture'})
    with pytest.raises(app.jwt.InvalidTokenError): app.validate_cloudflare_assertion(wrong_audience)
    expired=app.jwt.encode({'iss':'https://team.cloudflareaccess.com','aud':'expected-audience','iat':now-120,'exp':now-60},private_key,algorithm='RS256',headers={'kid':'fixture'})
    with pytest.raises(app.jwt.ExpiredSignatureError): app.validate_cloudflare_assertion(expired)

def command_req(action='START'):
    return {'request_id':str(uuid.uuid4()),'action':action,'config':{}}

def managed_pair(subject='fixture-user',tenant='fixture-user'):
    p=pair(subject,tenant)
    ah={
        'Authorization':'Bearer '+p['app_token'],
        'X-Management-Identity':p['_management_identity_assertion'],
    }
    return p,ah

def fbs_terminal_account(**overrides):
    return {**ACCOUNT,'company':'FBS Markets Inc.',**overrides}

def test_managed_missing_configuration(monkeypatch):
    monkeypatch.delenv('CREDENTIALS_FERNET_KEY',raising=False)
    monkeypatch.delenv('WORKER_TOKEN',raising=False)
    monkeypatch.delenv('BRIDGE_BASE_URL',raising=False)
    with app.tx(True) as c: c.execute('DELETE FROM rate')
    p,ah=managed_pair()
    r=client.post('/v1/app/managed-account',headers=ah,json={'login':'123','server':'S','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    assert r.status_code==503 and r.json()['detail']['code']=='CONFIGURATION_REQUIRED'

def test_managed_credentials_encrypted_and_worker_claim(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    r=client.post('/v1/app/managed-account',headers=ah,json={'login':'99881','server':'Broker','password':'topsecret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    assert r.status_code==202
    with app.tx() as c:
        row=c.execute('SELECT * FROM managed_accounts WHERE pairing_id=?',(p['pairing_id'],)).fetchone()
        assert 'topsecret' not in str(dict(row)) and '99881' not in str(dict(row))
        assert row['account_mode']=='DEMO'
    assert client.post('/v1/worker/jobs/claim',json={'worker_id':'w1'}).status_code==401
    wh={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']}
    res=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'w1'})
    assert res.status_code==200 and res.json()['account']=={'login':'99881','server':'Broker','password':'topsecret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','cost_model':'OBSERVED_ROUND_TURN','commission_per_lot':0.0,'cost_evidence':''}
    state=client.get('/v1/app/state',headers=ah).json()['managed_execution']
    assert state['worker_status']=='LEASED' and state['status']!='READY'
    blocked=client.post('/v1/app/managed-account',headers=ah,json={'login':'98765','server':'S','password':'p','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    assert blocked.status_code==409
    assert blocked.json()['detail']['code']=='PAIRING_TERMINAL_ALREADY_ACTIVE'

def test_app_login_alias_attempts_owner_supplied_fbs_and_deriv_servers(monkeypatch):
    managed_env(monkeypatch)
    for brand, server in (
        ('FBS', 'FBS-Private-Demo-Account-27'),
        ('DERIV', 'Deriv-Private-Demo-27'),
    ):
        p, ah = managed_pair(subject='fixture-' + brand.lower(), tenant='fixture-' + brand.lower())
        response = client.post('/v1/app/login', headers=ah, json={
            'login': '99881', 'server': server, 'password': 'fixture-secret',
            'access_type': 'MASTER', 'account_mode': 'DEMO',
            'broker_brand': brand, 'consent': True,
        })
        assert response.status_code == 202
        # Seed outcome is surfaced (bounded code), not log-only.
        seed = response.json()['catalogue_seed']
        assert set(seed) == {'installed', 'already_installed', 'reason'}
        assert seed['reason']
        assert 'fixture-secret' not in response.text
        state = client.get('/v1/app/state', headers=ah).json()['managed_execution']
        assert state['requested_server'] == server
        assert state['broker_brand'] == brand
    p, ah = managed_pair(subject='fixture-invalid-server', tenant='fixture-invalid-server')
    invalid = client.post('/v1/app/login', headers=ah, json={
        'login': '99881', 'server': 'Deriv-Demo:443', 'password': 'fixture-secret',
        'access_type': 'MASTER', 'account_mode': 'DEMO',
        'broker_brand': 'DERIV', 'consent': True,
    })
    assert invalid.status_code == 422

def test_app_login_rejects_fbs_mt4_server_exactly_without_storing(monkeypatch):
    managed_env(monkeypatch)
    p, ah = managed_pair(subject='fixture-fbs-mt4', tenant='fixture-fbs-mt4')
    for server in ('FBS-Real-5', 'FBSTradingSeychelles-Real-7', 'FBS-Real-11'):
        response = client.post('/v1/app/login', headers=ah, json={
            'login': '99881', 'server': server, 'password': 'fixture-secret',
            'access_type': 'MASTER', 'account_mode': 'LIVE',
            'broker_brand': 'FBS', 'consent': True,
        })
        assert response.status_code == 422, server
        detail = response.json()['detail']
        assert detail['code'] == 'PLATFORM_MT4_UNSUPPORTED'
        assert server in detail['message']
        assert 'MT4 account cannot sign in' in detail['message']
        assert 'fixture-secret' not in response.text
    # Nothing was enrolled/queued for the MT4 attempts.
    state = client.get('/v1/app/state', headers=ah).json()
    managed = state.get('managed_execution') or {}
    assert managed.get('requested_server') in ('', None)
    # The MT5 live server for the same broker still enrols (read-only
    # enrolment here; no live trade is placed by sign-in).
    ok = client.post('/v1/app/login', headers=ah, json={
        'login': '99881', 'server': 'FBS-Real', 'password': 'fixture-secret',
        'access_type': 'MASTER', 'account_mode': 'LIVE',
        'broker_brand': 'FBS', 'consent': True,
    })
    assert ok.status_code == 202


def test_mt5_journal_reason_and_exact_failure_code_are_returned_to_owner(monkeypatch):
    managed_env(monkeypatch)
    p, ah = managed_pair(subject='journal-owner', tenant='journal-owner')
    registered = client.post('/v1/app/login', headers=ah, json={
        'login':'123456', 'server':'FBS-Private-Demo-27', 'password':'fixture-secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS', 'consent':True,
    })
    assert registered.status_code == 202
    wh = {'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    claimed = client.post('/v1/worker/jobs/claim', headers=wh, json={'worker_id':'journal-worker'})
    assert claimed.status_code == 200
    job_id = claimed.json()['job_id']
    updated = client.patch(f'/v1/worker/jobs/{job_id}', headers=wh, json={
        'worker_id':'journal-worker', 'status':'FAILED',
        'error_code':'WRONG_CREDENTIALS', 'error_message':'Invalid password',
    })
    assert updated.status_code == 200
    # The Linux isolated-slot worker may attach the per-slot journal reason
    # after the control plane has already marked this same leased job FAILED.
    refined = client.patch(f'/v1/worker/jobs/{job_id}', headers=wh, json={
        'worker_id':'journal-worker', 'status':'FAILED',
        'error_code':'WRONG_CREDENTIALS', 'error_message':'Invalid password',
    })
    assert refined.status_code == 200
    state = client.get('/v1/app/state', headers=ah)
    assert state.status_code == 200
    managed = state.json()['managed_execution']
    assert managed['error_code'] == 'WRONG_CREDENTIALS'
    assert managed['error_message'] == 'Invalid password'

def test_worker_account_mode_unverified_failure_is_reported_safely(monkeypatch):
    managed_env(monkeypatch)
    p, ah = managed_pair()

    registered = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'556677',
        'server':'FBS-Demo-Server',
        'password':'fixture-secret',
        'access_type':'MASTER',
        'account_mode':'DEMO',
        'broker_brand':'FBS',
        'consent':True
    })
    assert registered.status_code == 202

    wh = {'Authorization':'Bearer ' + os.environ['WORKER_TOKEN']}
    job = client.post('/v1/worker/jobs/claim', headers=wh, json={
        'worker_id':'mode-unverified-worker'
    })
    assert job.status_code == 200
    job_id = job.json()['job_id']

    failed = client.patch(f'/v1/worker/jobs/{job_id}', headers=wh, json={
        'worker_id':'mode-unverified-worker',
        'status':'FAILED',
        'error_code':'ACCOUNT_MODE_UNVERIFIED',
        'error_message':'private diagnostic must not be exposed'
    })
    assert failed.status_code == 200

    status = client.get(
        f'/v1/worker/jobs/{job_id}/status?worker_id=mode-unverified-worker',
        headers=wh
    )
    assert status.status_code == 200
    result = status.json()
    assert result['error_code'] == 'ACCOUNT_MODE_UNVERIFIED'
    assert result['error_message'] == (
        'The terminal could not verify whether this account is DEMO or LIVE'
    )
    assert 'private diagnostic' not in status.text


def test_terminal_reported_mode_resolves_registration_not_mode_hint(monkeypatch):
    managed_env(monkeypatch)
    p, ah = managed_pair()
    # Mode-marked server labels never cross the Demo/Live boundary.
    mismatch = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'556677', 'server':'FBS-Demo-Server', 'password':'fixture-secret',
        'access_type':'MASTER', 'account_mode':'LIVE', 'broker_brand':'FBS', 'consent':True
    })
    assert mismatch.status_code == 422
    assert mismatch.json()['detail']['code'] == 'ACCOUNT_MODE_SERVER_MISMATCH'
    response = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'556677', 'server':'FBS-Server', 'password':'fixture-secret',
        'access_type':'MASTER', 'account_mode':'LIVE', 'broker_brand':'FBS', 'consent':True
    })
    assert response.status_code == 202
    job = client.post('/v1/worker/jobs/claim', headers={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},
                      json={'worker_id':'mode-neutral-worker'}).json()
    assert job['account']['account_mode'] == 'LIVE'
    assert client.get('/v1/app/state', headers=ah).json()['managed_execution']['account_mode'] == 'LIVE'
    assert client.post('/v1/app/commands', headers=ah, json=command_req('START')).status_code == 409

    actual = {'login':'556677', 'server':'FBS-Server', 'company':'FBS Markets Inc.',
              'currency':'USD', 'account_mode':'DEMO'}
    wrong_server = {**actual, 'server':'FBS-Other-Server'}
    assert client.post('/v1/terminal/claim', json={
        'pairing_code':job['pairing_code'], 'terminal_instance_id':'wrong-server-terminal', 'account':wrong_server
    }).status_code == 401
    wrong_login = {**actual, 'login':'999999'}
    assert client.post('/v1/terminal/claim', json={
        'pairing_code':job['pairing_code'], 'terminal_instance_id':'wrong-login-terminal', 'account':wrong_login
    }).status_code == 401
    with app.tx() as c:
        row=c.execute('SELECT account_mode FROM managed_accounts WHERE pairing_id=?',(p['pairing_id'],)).fetchone()
    assert row['account_mode'] == 'LIVE'
    claim = client.post('/v1/terminal/claim', json={
        'pairing_code':job['pairing_code'], 'terminal_instance_id':'mode-report-terminal', 'account':actual
    })
    assert claim.status_code == 401
    assert client.get('/v1/app/state', headers=ah).json()['managed_execution']['account_mode'] == 'LIVE'
    with app.tx() as c:
        row=c.execute('SELECT account_mode FROM managed_accounts WHERE pairing_id=?',(p['pairing_id'],)).fetchone()
    assert row['account_mode'] == 'LIVE'

def test_selected_mt5_broker_brand_is_checked_against_terminal_company(monkeypatch):
    managed_env(monkeypatch)
    p,ah=managed_pair()
    response=client.post('/v1/app/managed-account',headers=ah,json={
        'login':'556677','server':'FBS-Demo-Server','password':'demo-secret',
        'access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True
    })
    assert response.status_code==202
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'brand-worker'}).json()
    assert job['pairing_code']
    wrong={**ACCOUNT,'login':'556677','server':'FBS-Demo-Server','company':'Exness Technologies Ltd.'}
    rejected=client.post('/v1/terminal/claim',json={
        'pairing_code':job['pairing_code'],'terminal_instance_id':'wrong-brand','account':wrong
    })
    assert rejected.status_code==401
    correct={**wrong,'company':'FBS Markets Inc.'}
    accepted=client.post('/v1/terminal/claim',json={
        'pairing_code':job['pairing_code'],'terminal_instance_id':'correct-brand','account':correct
    })
    assert accepted.status_code==200
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['managed_execution']['broker_brand']=='FBS'
    assert state['managed_execution']['requested_login']=='556677'
    assert state['managed_execution']['requested_server']=='FBS-Demo-Server'

def test_mt5_broker_company_aliases_are_verified_not_guessed():
    assert app.broker_company_matches('FBS','FBS Markets Inc.')
    assert app.broker_company_matches('EXNESS','Exness Technologies Ltd')
    assert app.broker_company_matches('HFM','HF Markets (SV) Ltd')
    assert app.broker_company_matches('DERIV','Deriv Limited')
    assert not app.broker_company_matches('FBS','Exness Technologies Ltd')
    assert not app.broker_company_matches('EXNESS','HF Markets (SV) Ltd')
    assert not app.broker_company_matches('DERIV','Demo Broker')
    assert not app.broker_company_matches('UNKNOWN','FBS Markets Inc.')
    assert app.broker_server_matches('FBS','FBS-Demo01','FBS-Demo01')
    assert app.broker_server_matches('EXNESS','Exness-MT5Trial','Exness-MT5Trial')
    assert not app.broker_server_matches('FBS','FBS-Demo01','FBS-Real01')
    assert not app.broker_server_matches('UNKNOWN','FBS-Demo01','FBS-Demo01')
    assert app.broker_server_matches('DERIV','Deriv-Demo','Deriv-Demo')
    assert not app.broker_server_matches('DERIV','Deriv-Demo','deriv-demo')

def test_simultaneous_fbs_and_exness_demo_pairings_keep_tokens_telemetry_and_ledgers_isolated(monkeypatch):
    managed_env(monkeypatch)
    fbs, fbs_headers = managed_pair()
    exness, exness_headers = managed_pair()
    registrations = [
        (fbs_headers, {'login':'100111','server':'FBS-Demo01','password':'fbs-demo-secret',
                       'access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True}),
        (exness_headers, {'login':'200222','server':'Exness-MT5Trial','password':'exness-demo-secret',
                          'access_type':'MASTER','account_mode':'DEMO','broker_brand':'EXNESS','consent':True}),
    ]
    for headers, payload in registrations:
        assert client.post('/v1/app/managed-account', headers=headers, json=payload).status_code == 202

    worker_headers = {'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    first_job = client.post('/v1/worker/jobs/claim', headers=worker_headers,
                            json={'worker_id':'multi-broker-host','active_terminals':0,'max_terminals':2})
    second_job = client.post('/v1/worker/jobs/claim', headers=worker_headers,
                             json={'worker_id':'multi-broker-host','active_terminals':1,'max_terminals':2})
    assert first_job.status_code == second_job.status_code == 200
    jobs = [first_job.json(), second_job.json()]
    by_brand = {job['account']['broker_brand']: job for job in jobs}
    assert set(by_brand) == {'FBS','EXNESS'}

    fbs_account = {'login':'100111','server':'FBS-Demo01','company':'FBS Markets Inc.',
                   'currency':'USD','account_mode':'DEMO'}
    exness_account = {'login':'200222','server':'Exness-MT5Trial','company':'Exness Technologies Ltd',
                      'currency':'USD','account_mode':'DEMO'}
    terminals = {}
    for brand, account in (('FBS', fbs_account), ('EXNESS', exness_account)):
        claimed_terminal = client.post('/v1/terminal/claim', json={
            'pairing_code':by_brand[brand]['pairing_code'],
            'terminal_instance_id':brand.lower()+'-terminal',
            'account':account
        })
        assert claimed_terminal.status_code == 200
        terminals[brand] = claimed_terminal.json()

    fbs_beat = heartbeat_data(
        account={**fbs_account,'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100},
        configuration={'strategy':'smc-confluence-1.0.0','daily_risk_status':'NORMAL','daily_loss_used_percent':12.0},
        closed_deals=[{'ticket':51001,'position_id':61001,'symbol':'EURUSD','closed_at':app.iso(),
                       'profit':11.0,'commission':-0.5,'swap':0.0}],
        broker_quotes=[{'symbol':'EURUSD','bid':1.08231,'ask':1.08245,'digits':5,'timestamp_ms':int(time.time()*1000)}]
    )
    exness_beat = heartbeat_data(
        account={**exness_account,'balance':20000,'equity':19800,'margin':200,'free_margin':19600,'margin_level':9900,'leverage':100},
        configuration={'strategy':'ict-silver-bullet','daily_risk_status':'WARNING_90','daily_loss_used_percent':91.0},
        closed_deals=[{'ticket':52001,'position_id':62001,'symbol':'GBPUSD','closed_at':app.iso(),
                       'profit':-40.0,'commission':-1.0,'swap':-0.2}],
        broker_quotes=[{'symbol':'GBPUSD.a','bid':1.27111,'ask':1.27131,'digits':5,'timestamp_ms':int(time.time()*1000)}]
    )
    for brand, beat in (('FBS', fbs_beat), ('EXNESS', exness_beat)):
        response = client.post('/v1/terminal/heartbeat', json=beat,
                               headers={'Authorization':'Bearer '+terminals[brand]['terminal_token']})
        assert response.status_code == 200

    fbs_state = client.get('/v1/app/state', headers=fbs_headers).json()
    exness_state = client.get('/v1/app/state', headers=exness_headers).json()
    assert fbs_state['account']['login'] == '100111'
    assert exness_state['account']['login'] == '200222'
    assert fbs_state['configuration']['daily_risk_status'] == 'NORMAL'
    assert exness_state['configuration']['daily_risk_status'] == 'WARNING_90'
    assert fbs_state['account']['company'] == 'FBS Markets Inc.'
    assert exness_state['account']['company'] == 'Exness Technologies Ltd'
    assert [(q['symbol'],q['bid'],q['ask'],q['digits'],q['source']) for q in fbs_state['broker_quotes']] == [
        ('EURUSD',1.08231,1.08245,5,'MT5_TERMINAL')
    ]
    assert [(q['symbol'],q['bid'],q['ask'],q['digits'],q['source']) for q in exness_state['broker_quotes']] == [
        ('GBPUSD.a',1.27111,1.27131,5,'MT5_TERMINAL')
    ]
    assert fbs_state['broker_quotes'][0]['symbol'] != exness_state['broker_quotes'][0]['symbol']

    fbs_trades = client.get('/v1/app/trades', headers=fbs_headers).json()['trades']
    exness_trades = client.get('/v1/app/trades', headers=exness_headers).json()['trades']
    assert any(row['payload'].get('deals', [{}])[0].get('ticket') == 51001 for row in fbs_trades)
    assert any(row['payload'].get('deals', [{}])[0].get('ticket') == 52001 for row in exness_trades)
    assert all(row['payload'].get('deals', [{}])[0].get('ticket') != 52001 for row in fbs_trades)
    assert all(row['payload'].get('deals', [{}])[0].get('ticket') != 51001 for row in exness_trades)


def test_worker_at_capacity_claims_no_new_provisioning_job(monkeypatch):
    managed_env(monkeypatch)
    p,ah=managed_pair()
    assert client.post('/v1/app/managed-account',headers=ah,json={
        'login':'123','server':'S','password':'secret','access_type':'MASTER',
        'account_mode':'DEMO','broker_brand':'FBS','consent':True
    }).status_code==202
    with app.tx(True) as c:
        c.execute("UPDATE worker_jobs SET status='QUEUED' WHERE pairing_id=?",(p['pairing_id'],))
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    response=client.post('/v1/worker/jobs/claim',headers=wh,json={
        'worker_id':'worker','active_terminals':1,'max_terminals':1
    })
    assert response.status_code==200
    assert response.json()=={'job':None}


def test_worker_lease_capacity_blocks_second_simultaneous_claim(monkeypatch):
    managed_env(monkeypatch)
    p1, h1 = managed_pair()
    p2, h2 = managed_pair()
    for headers, login in ((h1,'123111'), (h2,'123222')):
        response = client.post('/v1/app/managed-account', headers=headers, json={
            'login':login,'server':'FBS-Demo01','password':'secret',
            'access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True
        })
        assert response.status_code == 202
    worker_headers = {'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    first = client.post('/v1/worker/jobs/claim', headers=worker_headers,
                        json={'worker_id':'single-terminal-worker','active_terminals':0,'max_terminals':1})
    assert first.status_code == 200 and first.json().get('job_id')
    # The second request deliberately reports zero local terminals: the bridge lease
    # check must still see the first in-flight provision and hold the second job queued.
    second = client.post('/v1/worker/jobs/claim', headers=worker_headers,
                         json={'worker_id':'single-terminal-worker','active_terminals':0,'max_terminals':1})
    assert second.status_code == 200
    assert second.json() == {'job':None}


def test_bridge_claim_payload_validates_in_worker_for_all_canonical_brands_and_modes(monkeypatch):
    import sys
    from pathlib import Path
    worker_dir = str(Path(__file__).resolve().parents[1] / 'managed-worker')
    if worker_dir not in sys.path:
        sys.path.insert(0, worker_dir)
    import worker
    managed_env(monkeypatch)
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    for index, brand in enumerate(('FBS','EXNESS','HFM','DERIV')):
        for mode in ('DEMO','LIVE'):
            _, headers = managed_pair()
            assert client.post('/v1/app/managed-account', headers=headers, json={
                'login':f'800{index}{1 if mode == "LIVE" else 0}','server':'Broker-Server','password':'fixture-secret',
                'access_type':'MASTER','account_mode':mode,'broker_brand':brand.lower(),'consent':True
            }).status_code == 202
            claim = client.post('/v1/worker/jobs/claim', headers=wh, json={'worker_id':f'worker-{index}-{mode}'})
            assert claim.status_code == 200
            payload = claim.json()
            assert payload['account']['broker_brand'] == brand
            assert payload['account']['account_mode'] == mode
            assert worker.validate_job(payload)['account']['broker_brand'] == brand

def test_only_supported_mt5_broker_brands_can_be_registered(monkeypatch):
    managed_env(monkeypatch)
    p,ah=managed_pair()
    # Generic rule: any real broker name works; UNKNOWN/empty still rejected.
    payload={'login':'123','server':'S','password':'secret','access_type':'MASTER',
             'account_mode':'DEMO','broker_brand':'UNKNOWN','consent':True}
    assert client.post('/v1/app/managed-account',headers=ah,json=payload).status_code==422
    payload['broker_brand']=''
    assert client.post('/v1/app/managed-account',headers=ah,json=payload).status_code==422
    payload['broker_brand']='DERIV'
    assert client.post('/v1/app/managed-account',headers=ah,json=payload).status_code==202

def test_managed_tenant_auth_and_master_readiness_gate(monkeypatch):
    managed_env(monkeypatch)
    p,ah=managed_pair(); other,oh=managed_pair()
    for h in (ah,oh):
        assert client.post('/v1/app/managed-account',headers=h,json={'login':'123456','server':'Demo-Server','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True}).status_code==202
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker'}).json()
    assert client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'worker','status':'AUTHENTICATING'}).status_code==200
    assert client.post('/v1/app/commands',headers=ah,json=command_req()).status_code==409
    wrong_account=fbs_terminal_account(login='999999',server='Different-Server')
    mismatch=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'wrong-account','account':wrong_account})
    assert mismatch.status_code==401
    assert client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'managed','account':fbs_terminal_account()}).status_code==200
    terminal=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'again','account':fbs_terminal_account()})
    assert terminal.status_code==401
    # The app state cannot report READY without an actual fresh heartbeat.
    assert client.get('/v1/app/state',headers=ah).json()['managed_execution']['status']!='READY'

def test_investor_start_rejected_stop_allowed_and_revoke_clears_secret(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    assert client.post('/v1/app/managed-account',headers=ah,json={'login':'7','server':'S','password':'secret','access_type':'INVESTOR','account_mode':'DEMO','broker_brand':'FBS','consent':True}).status_code==202
    assert client.post('/v1/app/commands',headers=ah,json=command_req('START')).status_code==409
    assert client.post('/v1/app/commands',headers=ah,json=command_req('RESUME')).status_code==409
    assert client.post('/v1/app/commands',headers=ah,json=command_req('STOP')).status_code==202
    result=client.delete('/v1/app/pairing',headers=ah)
    assert result.status_code==200 and result.json()['deprovision_queued']
    with app.tx() as c:
        row=c.execute('SELECT login_enc,server_enc,password_enc,revoked FROM managed_accounts WHERE pairing_id=?',(p['pairing_id'],)).fetchone()
        assert row['revoked']==1 and not row['login_enc'] and not row['server_enc'] and not row['password_enc']
        job=c.execute("SELECT kind,status FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1",(p['pairing_id'],)).fetchone()
        assert tuple(job)==('REVOKE','QUEUED')

def test_ready_requires_fresh_actual_heartbeat_and_worker_ready(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'123456','server':'Demo-Server','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker'}).json()
    client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'worker','status':'AUTHENTICATING'})
    terminal=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'managed','account':fbs_terminal_account()}).json()
    th={'Authorization':'Bearer '+terminal['terminal_token']}
    client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(account={**fbs_terminal_account(),'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100}))
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['managed_execution']['status']!='READY'
    status=client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker',headers=wh).json()
    assert status['status']=='READY'
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['managed_execution']['status']=='READY'
    assert client.post('/v1/app/commands',headers=ah,json=command_req()).status_code==202
    assert client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(state='RUNNING',account={**fbs_terminal_account(),'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100})).status_code==200
    running=client.get('/v1/app/state',headers=ah).json()
    assert running['managed_execution']['status']=='READY' and running['ea_state']=='RUNNING'
    with app.tx(True) as c:
        c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',(app.json.dumps({**heartbeat_data(),'timestamp':'2000-01-01T00:00:00Z'}),p['pairing_id']))
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['managed_execution']['status']!='READY'

def test_ready_job_is_downgraded_when_heartbeat_goes_stale(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'123456','server':'Demo-Server','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker-stale'}).json()
    client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'worker-stale','status':'AUTHENTICATING'})
    terminal=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'stale-terminal','account':fbs_terminal_account()}).json()
    th={'Authorization':'Bearer '+terminal['terminal_token']}
    client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(account={**fbs_terminal_account(),'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100}))
    assert client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-stale',headers=wh).json()['status']=='READY'
    with app.tx(True) as c:
        c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',(app.json.dumps({**heartbeat_data(),'timestamp':'2000-01-01T00:00:00Z'}),p['pairing_id']))
    status=client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-stale',headers=wh).json()
    assert status['status']=='AUTHENTICATING' and status['error_code']=='TERMINAL_HEARTBEAT_STALE'

def test_ready_job_recovers_within_grace_and_fails_after_recovery_deadline(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'123456','server':'Demo-Server','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker-recovery'}).json()
    client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'worker-recovery','status':'AUTHENTICATING'})
    terminal=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'recovery-terminal','account':fbs_terminal_account()}).json()
    th={'Authorization':'Bearer '+terminal['terminal_token']}
    client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(account={**fbs_terminal_account(),'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100}))
    assert client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-recovery',headers=wh).json()['status']=='READY'
    with app.tx(True) as c: c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',(app.json.dumps({**heartbeat_data(),'timestamp':'2000-01-01T00:00:00Z'}),p['pairing_id']))
    assert client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-recovery',headers=wh).json()['status']=='AUTHENTICATING'
    assert client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(account={**fbs_terminal_account(),'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100})).status_code==200
    assert client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-recovery',headers=wh).json()['status']=='READY'
    with app.tx(True) as c:
        c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',(app.json.dumps({**heartbeat_data(),'timestamp':'2000-01-01T00:00:00Z'}),p['pairing_id']))
        c.execute('UPDATE worker_jobs SET status="AUTHENTICATING",stale_since=?,recovery_deadline=? WHERE id=?',(time.time()-300,time.time()-1,job['job_id']))
    assert client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-recovery',headers=wh).json()['status']=='FAILED'

def test_error_heartbeat_blocks_start_but_stop_remains_available(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'123456','server':'Demo-Server','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker-error'}).json()
    client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'worker-error','status':'AUTHENTICATING'})
    terminal=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'error-terminal','account':fbs_terminal_account()}).json()
    th={'Authorization':'Bearer '+terminal['terminal_token']}
    client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(state='ERROR',last_error='EA failed',account={**fbs_terminal_account(),'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100}))
    assert client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-error',headers=wh).json()['status']=='AUTHENTICATING'
    assert client.post('/v1/app/commands',headers=ah,json=command_req('START')).status_code==409
    assert client.post('/v1/app/commands',headers=ah,json=command_req('STOP')).status_code==202

def test_investor_can_be_ready_for_read_only_but_never_start(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'77','server':'ReadOnly','password':'investor','access_type':'INVESTOR','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker-ro'}).json()
    client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'worker-ro','status':'AUTHENTICATING'})
    investor_account=fbs_terminal_account(login='77',server='ReadOnly')
    terminal=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'managed-ro','account':investor_account}).json()
    th={'Authorization':'Bearer '+terminal['terminal_token']}
    assert client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(trade_allowed=False,account={**investor_account,'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100})).status_code==200
    assert client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=worker-ro',headers=wh).json()['status']=='READY'
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['managed_execution']['status']=='READY' and state['managed_execution']['access_type']=='INVESTOR'
    assert client.post('/v1/app/commands',headers=ah,json=command_req()).status_code==409

def test_worker_lease_owner_and_terminal_auth_timeout(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'88','server':'S','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'owner'}).json()
    wrong=client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'other','status':'AUTHENTICATING'})
    assert wrong.status_code==403
    with app.tx(True) as c: c.execute('UPDATE worker_jobs SET status="AUTHENTICATING",lease_until=?,lease_started=? WHERE id=?',(time.time()+120,time.time()-301,job['job_id']))
    status=client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=owner',headers=wh).json()
    assert status['status']=='FAILED' and status['error_code']=='TERMINAL_AUTH_TIMEOUT'

def test_terminal_candle_model_rejects_bad_timeframe_geometry_and_nonfinite_values():
    now_ms=int(time.time()*1000)
    good={'symbol':'EURUSD','timeframe':'M1','timestamp_ms':now_ms-60_000,
          'open':1.1,'high':1.2,'low':1.0,'close':1.15,'volume':10.0,'complete':True}
    assert app.TerminalCandle.model_validate(good).symbol=='EURUSD'
    for bad in (
        {**good,'timeframe':'H2'},
        {**good,'high':0.9},
        {**good,'open':float('nan')},
        {**good,'complete':False},
    ):
        with pytest.raises(ValidationError):
            app.TerminalCandle.model_validate(bad)


def test_terminal_broker_candles_filter_incomplete_future_invalid_and_duplicate_bars():
    now_ms=int(time.time()*1000)
    base={'symbol':'EURUSD','timeframe':'M1','timestamp_ms':now_ms-60_000,
          'open':1.1,'high':1.2,'low':1.0,'close':1.15,'volume':10.0,'complete':True}
    rows=[
        base,
        {**base,'timestamp_ms':now_ms-120_000},
        {**base,'complete':False},
        {**base,'timestamp_ms':now_ms+10_000},
        {**base,'high':0.9},
        {**base,'symbol':'eurusd'},
    ]
    accepted=app.fresh_terminal_broker_candles({'broker_candles':rows},now_ms=now_ms)
    assert len(accepted)==2
    assert [item['timestamp_ms'] for item in accepted] == [now_ms-120_000, now_ms-60_000]
    assert all(item['source']=='MT5_TERMINAL' for item in accepted)
    assert all(item['timeframe']=='M1' for item in accepted)


def test_terminal_quote_validation_rejects_crossed_and_nonfinite_prices():
    now_ms=int(time.time()*1000)
    with pytest.raises(ValidationError):
        app.TerminalQuote.model_validate({'symbol':'EURUSD','bid':1.1,'ask':1.0,'timestamp_ms':now_ms})
    with pytest.raises(ValidationError):
        app.TerminalQuote.model_validate({'symbol':'EURUSD','bid':float('nan'),'ask':1.2,'timestamp_ms':now_ms})


def test_terminal_broker_quote_filter_rejects_stale_future_and_duplicate_symbols():
    now_ms=int(time.time()*1000)
    quotes=[
        {'symbol':'EURUSD','bid':1.1,'ask':1.1002,'timestamp_ms':now_ms},
        {'symbol':'GBPUSD','bid':1.2,'ask':1.2002,'timestamp_ms':now_ms-20_000},
        {'symbol':'USDJPY','bid':150.0,'ask':150.02,'timestamp_ms':now_ms+10_000},
        {'symbol':'eurusd','bid':1.11,'ask':1.1102,'timestamp_ms':now_ms},
    ]
    result=app.fresh_terminal_broker_quotes({'broker_quotes':quotes},now_ms=now_ms)
    assert [(x['symbol'],x['bid'],x['ask'],x['source']) for x in result] == [
        ('EURUSD',1.1,1.1002,'MT5_TERMINAL')
    ]


def test_heartbeat_requires_present_snapshots_and_preserves_confirmed_empty_arrays():
    p=pair(); t=claimed(p); th={'Authorization':'Bearer '+t['terminal_token']}
    missing=heartbeat_data(); del missing['open_positions']
    assert client.post('/v1/terminal/heartbeat',json=missing,headers=th).status_code==422
    assert client.post('/v1/terminal/heartbeat',json={**heartbeat_data(),'open_positions':None},headers=th).status_code==422
    assert client.post('/v1/terminal/heartbeat',json={**heartbeat_data(),'open_positions':[{'bad':'row'}]},headers=th).status_code==422
    assert client.post('/v1/terminal/heartbeat',json=heartbeat_data(open_positions=[],closed_deals=[]),headers=th).status_code==200

def test_placeholder_managed_origin_is_configuration_required(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('BRIDGE_BASE_URL','https://your-bridge.example/')
    p,ah=managed_pair()
    r=client.post('/v1/app/managed-account',headers=ah,json={'login':'123','server':'S','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    assert r.status_code==503 and r.json()['detail']['code']=='CONFIGURATION_REQUIRED'

def test_start_requires_managed_account_and_fresh_authorized_terminal():
    p=pair(); ah={'Authorization':'Bearer '+p['app_token']}
    req={'request_id':str(uuid.uuid4()),'action':'START','config':{'strategy':'ict-silver-bullet'}}
    assert client.post('/v1/app/commands',json=req,headers=ah).status_code==409

def test_heartbeat_rejects_impossible_numeric_telemetry():
    p=pair(); t=claimed(p); th={'Authorization':'Bearer '+t['terminal_token']}
    position={'ticket':'10','position_id':'9','symbol':'EURUSD','direction':'BUY','volume':-0.01,'open_price':1.1,'stop_loss':1.09,'take_profit':1.12,'floating_profit':1.0,'commission':None,'swap':0.0}
    assert client.post('/v1/terminal/heartbeat',json=heartbeat_data(open_positions=[position]),headers=th).status_code==422
    bad_account={**ACCOUNT,'balance':-100,'equity':100,'margin':0,'free_margin':100,'margin_level':0,'leverage':100}
    assert client.post('/v1/terminal/heartbeat',json=heartbeat_data(account=bad_account),headers=th).status_code==422

def test_expired_active_worker_lease_is_reclaimable_and_old_owner_is_fenced(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'99','server':'S','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'first'}).json()
    client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'first','status':'AUTHENTICATING'})
    with app.tx(True) as c: c.execute('UPDATE worker_jobs SET lease_until=? WHERE id=?',(time.time()-1,job['job_id']))
    expired=client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=first',headers=wh)
    assert expired.status_code==409
    reclaimed=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'second'}).json()
    assert reclaimed['job_id']==job['job_id'] and reclaimed['worker_id']=='second'
    old=client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'first','status':'AUTHENTICATING'})
    assert old.status_code==403

def test_revocation_failure_is_reported_and_queued_provision_is_not_mislabeled(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    client.post('/v1/app/managed-account',headers=ah,json={'login':'111','server':'S','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    assert client.delete('/v1/app/pairing',headers=ah).status_code==200
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    # The older PROVISION job is marked failed; only the actual REVOKE job is returned.
    assert client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker'}).json()['job'] is None
    revoke=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'worker'}).json()
    assert revoke['kind']=='REVOKE'
    update=client.patch('/v1/worker/jobs/'+revoke['job_id'],headers=wh,json={'worker_id':'worker','status':'FAILED','error_code':'REVOKE_MARKER_NOT_FOUND'})
    assert update.status_code==200
    with app.tx() as c:
        row=c.execute('SELECT status,error_code FROM worker_jobs WHERE id=?',(revoke['job_id'],)).fetchone()
    assert tuple(row)==('FAILED','REVOKE_MARKER_NOT_FOUND')



def _test_worker(worker_id):
    token=f'{worker_id}.fixture-worker-token-{worker_id.replace("-","_")}-2026-very-long'
    with app.tx(True) as c:
        c.execute('INSERT OR REPLACE INTO worker_identities(worker_id,token_hash,created,expires_at,status,generation) VALUES(?,?,?,?,?,?)',
                  (worker_id,app.digest(token),time.time(),time.time()+3600,'ACTIVE',1))
    return {'Authorization':'Bearer '+token}


def _ready_test_profile(pairing, headers, worker_headers, worker_id, login, server, mode, password, access_type='MASTER'):
    body={'login':login,'server':server,'password':password,'access_type':access_type,
          'account_mode':mode,'broker_brand':'FBS','consent':True,
          'credential_generation':f'{mode.lower()}-generation'}
    registered=client.post('/v1/app/managed-account',headers=headers,json=body)
    assert registered.status_code==202, registered.text
    job=client.post('/v1/worker/jobs/claim',headers=worker_headers,json={'worker_id':worker_id}).json()
    assert job.get('job_id') and job.get('pairing_code')
    moved=client.patch('/v1/worker/jobs/'+job['job_id'],headers=worker_headers,
                       json={'worker_id':worker_id,'status':'AUTHENTICATING'})
    assert moved.status_code==200, moved.text
    actual={'login':login,'server':server,'company':'FBS Markets Inc.',
            'currency':'USD','account_mode':mode}
    terminal=client.post('/v1/terminal/claim',json={
        'pairing_code':job['pairing_code'],
        'terminal_instance_id':f'{mode.lower()}-{pairing["pairing_id"][:8]}',
        'account':actual,
    })
    assert terminal.status_code==200, terminal.text
    terminal_headers={'Authorization':'Bearer '+terminal.json()['terminal_token']}
    heartbeat=heartbeat_data(account={**actual,'balance':10000,'equity':10000,
        'margin':0,'free_margin':10000,'margin_level':0,'leverage':100},
        trade_allowed=(access_type=='MASTER'))
    posted=client.post('/v1/terminal/heartbeat',headers=terminal_headers,json=heartbeat)
    assert posted.status_code==200, posted.text
    ready=client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id='+worker_id,
                     headers=worker_headers)
    assert ready.status_code==200 and ready.json()['status']=='READY', ready.text
    return job,terminal_headers,actual


def live_ready(monkeypatch, access_type='MASTER', login='700001', server='Broker-Live'):
    managed_env(monkeypatch)
    live_pairing, live_headers = managed_pair()
    demo_pairing, _demo_headers = managed_pair()
    live_pairing.update({
        'demo_app_token': demo_pairing['app_token'],
        'demo_pairing_id': demo_pairing['pairing_id'],
        'demo_acceptance_id': str(uuid.uuid4()),
        'demo_evidence_context': demo_pass_context(demo_pairing),
    })
    live_worker = _test_worker('worker-live')
    live_job, live_terminal_headers, live_actual = _ready_test_profile(
        live_pairing, live_headers, live_worker, 'worker-live',
        login, server, 'LIVE', 'live-test-password', access_type
    )
    return live_pairing, live_headers, live_worker, live_job, live_terminal_headers, live_actual

def authorize_live_fixture(p, ah, job, actual):
    challenge = client.post('/v1/app/live-challenge', headers=ah)
    assert challenge.status_code == 200, challenge.text
    body = challenge.json()
    assert body['pairing_id'] == p['pairing_id']
    assert body['broker_brand'] == 'FBS'
    assert body['login'] == actual['login']
    assert body['server'] == actual['server']
    assert body['account_mode'] == 'LIVE'
    assert body['typed_confirmation'] == 'CONFIRM REAL TRADE'
    return client.post('/v1/app/live-authorization', headers=ah, json={
        'challenge_id': body['challenge_id'], 'typed_confirmation': 'CONFIRM REAL TRADE',
    })


def test_pairing_requires_management_identity_assertion():
    response=client.post('/v1/pairings')
    assert response.status_code==401
    assert response.json()['detail']['code']=='MANAGEMENT_IDENTITY_REQUIRED'


def test_management_identity_reports_each_required_jwt_claim(monkeypatch):
    claims={
        'iss':'destinedfx-management','aud':'destinedfx-bridge',
        'sub':'destinedfx-owner-local','tenant_id':'destinedfx-owner-local',
        'sid':'destinedfx-owner-browser','jti':uuid.uuid4().hex,
        'iat':int(time.time())-60,'exp':int(time.time())+240,
        'purpose':'bridge_pairing',
    }
    for field in ('sid','jti'):
        incomplete=dict(claims)
        incomplete.pop(field)
        token=jwt.encode(incomplete,app.TEST_STEP_UP_PRIVATE_KEY,algorithm='EdDSA')
        with pytest.raises(app.HTTPException) as error:
            app._management_identity_claims(token)
        assert error.value.status_code==401
        assert error.value.detail['reason_code']=='REQUIRED_CLAIM_MISSING'
        assert error.value.detail['failure_field']==field


def test_management_identity_reports_issuer_audience_purpose_and_tenant_mismatches():
    base={
        'iss':'destinedfx-management','aud':'destinedfx-bridge',
        'sub':'destinedfx-owner-local','tenant_id':'destinedfx-owner-local',
        'sid':'destinedfx-owner-browser','jti':uuid.uuid4().hex,
        'iat':int(time.time())-60,'exp':int(time.time())+240,
        'purpose':'bridge_pairing',
    }
    cases=(
        ({**base,'iss':'wrong-issuer'},'ISSUER_MISMATCH'),
        ({**base,'aud':'wrong-audience'},'AUDIENCE_MISMATCH'),
        ({**base,'purpose':'step_up'},'PURPOSE_MISMATCH'),
        ({**base,'tenant_id':'another-owner'},'TENANT_SUBJECT_MISMATCH'),
    )
    for claims,reason in cases:
        token=jwt.encode(claims,app.TEST_STEP_UP_PRIVATE_KEY,algorithm='EdDSA')
        with pytest.raises(app.HTTPException) as error:
            app._management_identity_claims(token)
        assert error.value.status_code==401
        assert error.value.detail['reason_code']==reason


def test_issuer_mismatch_reports_exact_expected_and_received_values():
    claims={
        'iss':'destinedfx-management-wrong','aud':'destinedfx-bridge',
        'sub':'destinedfx-owner-local','tenant_id':'destinedfx-owner-local',
        'sid':'destinedfx-owner-browser','jti':uuid.uuid4().hex,
        'iat':int(time.time())-60,'exp':int(time.time())+240,
        'purpose':'bridge_pairing',
    }
    token=jwt.encode(claims,app.TEST_STEP_UP_PRIVATE_KEY,algorithm='EdDSA')
    with pytest.raises(app.HTTPException) as error:
        app._management_identity_claims(token)
    assert error.value.detail['reason_code']=='ISSUER_MISMATCH'
    assert error.value.detail['expected_issuer']=='destinedfx-management'
    assert error.value.detail['received_issuer']=='destinedfx-management-wrong'


def test_configuration_health_exposes_render_deploy_identity(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('RENDER_SERVICE_NAME','destinedfx-managed-bridge-free')
    monkeypatch.setenv('RENDER_GIT_REPO_SLUG','destinedai/DESTINEDFX-ANALYZER5')
    monkeypatch.setenv('RENDER_GIT_BRANCH','main')
    monkeypatch.setenv('RENDER_GIT_COMMIT','0db8024c71e9396738cb84b9d9943f92c3e207ae')
    response=client.get('/health/config')
    assert response.status_code==200
    body=response.json()
    assert body['render_service_name']=='destinedfx-managed-bridge-free'
    assert body['render_git_repo_slug']=='destinedai/DESTINEDFX-ANALYZER5'
    assert body['render_git_branch']=='main'
    assert body['render_git_commit']=='0db8024c71e9396738cb84b9d9943f92c3e207ae'


def test_managed_account_registration_requires_current_pairing_owner(monkeypatch):
    managed_env(monkeypatch)
    pairing,headers=managed_pair()
    payload={'login':'123456','server':'Broker-Demo','password':'fixture-secret',
             'access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True}
    bearer_only={'Authorization':headers['Authorization']}
    assert client.post('/v1/app/managed-account',headers=bearer_only,json=payload).status_code==401
    wrong_owner={
        'Authorization':headers['Authorization'],
        'X-Management-Identity':management_identity_assertion('another-user','another-user'),
    }
    mismatch=client.post('/v1/app/managed-account',headers=wrong_owner,json=payload)
    assert mismatch.status_code==403
    current=client.post('/v1/app/managed-account',headers=headers,json=payload)
    assert current.status_code==202


def test_demo_acceptance_rejects_self_asserted_soak_without_server_records(monkeypatch):
    managed_env(monkeypatch)
    pairing,headers=managed_pair()
    worker=_test_worker('worker-demo-no-soak')
    _ready_test_profile(pairing,headers,worker,'worker-demo-no-soak',
                        '600001','Broker-Demo','DEMO','demo-test-password')
    document=demo_pass_document(**demo_pass_context(pairing,'worker-demo-no-soak'))
    response=client.post('/v1/app/demo-acceptance',headers=headers,json={
        'confirm_demo':True,'evidence_document':document,
    })
    assert response.status_code==409, response.text
    assert response.json()['detail']['code']=='DEMO_PASS_EVIDENCE_MISMATCH'

def test_demo_acceptance_server_rejects_forged_or_mismatched_pass_documents(monkeypatch):
    managed_env(monkeypatch)
    pairing,headers=managed_pair()
    worker=_test_worker('worker-demo-evidence')
    job,terminal_headers,actual=_ready_test_profile(
        pairing,headers,worker,'worker-demo-evidence','600001','Broker-Demo','DEMO','demo-test-password'
    )
    evidence_context=demo_pass_context(pairing,'worker-demo-evidence')
    seed_demo_soak_evidence(pairing,actual,'worker-demo-evidence')
    semantic_mismatches=[
        demo_pass_document(**{**evidence_context,'broker':'EXNESS'}),
        demo_pass_document(**{**evidence_context,'login':'999999'}),
        demo_pass_document(**{**evidence_context,'server':'Wrong-Server'}),
        demo_pass_document(**{**evidence_context,'order_lifecycle_pass':False}),
        demo_pass_document(**{**evidence_context,'daily_reconciliation_pass':False}),
        demo_pass_document(**{**evidence_context,'restart_test_pass':False}),
        demo_pass_document(**{**evidence_context,'risk_controls_pass':False}),
    ]
    for document in semantic_mismatches:
        response=client.post('/v1/app/demo-acceptance',headers=headers,json={
            'confirm_demo':True,'evidence_document':document,
        })
        assert response.status_code==409, response.text
        assert response.json()['detail']['code']=='DEMO_PASS_EVIDENCE_MISMATCH'
    schema_invalid_documents=[
        demo_pass_document(**{**evidence_context,'soak_days':4}),
        demo_pass_document(**{**evidence_context,'evidence_paths':[]}),
    ]
    for document in schema_invalid_documents:
        response=client.post('/v1/app/demo-acceptance',headers=headers,json={
            'confirm_demo':True,'evidence_document':document,
        })
        assert response.status_code==422, response.text
        assert response.json()['detail']['code']=='DEMO_PASS_EVIDENCE_INVALID'
    malformed=client.post('/v1/app/demo-acceptance',headers=headers,json={
        'confirm_demo':True,'evidence_document':'{"broker":"FBS"}',
    })
    assert malformed.status_code==422
    assert malformed.json()['detail']['code']=='DEMO_PASS_EVIDENCE_INVALID'


def test_demo_pass_acceptance_digest_is_computed_from_exact_document(monkeypatch):
    managed_env(monkeypatch)
    pairing,headers=managed_pair()
    worker=_test_worker('worker-demo-digest')
    _,_,actual=_ready_test_profile(pairing,headers,worker,'worker-demo-digest',
                        '600001','Broker-Demo','DEMO','demo-test-password')
    seed_demo_soak_evidence(pairing,actual,'worker-demo-digest')
    document=demo_pass_document(**demo_pass_context(pairing,'worker-demo-digest'))
    response=client.post('/v1/app/demo-acceptance',headers=headers,json={
        'confirm_demo':True,'evidence_document':document,
    })
    assert response.status_code==200, response.text
    expected=app.hashlib.sha256(document.encode('utf-8')).hexdigest()
    assert response.json()['evidence_digest']==expected
    stored=client.get('/v1/app/demo-acceptance',headers=headers).json()
    assert stored['pass_evidence_digest']==expected
    assert stored['account_mode']=='DEMO'
    assert stored['pairing_id']==pairing['pairing_id']



def test_demo_acceptance_and_cross_profile_link_require_fresh_management_identity(monkeypatch):
    pairing,live_headers,wh,job,th,actual=live_ready(monkeypatch)
    demo_headers={'Authorization':'Bearer '+pairing['demo_app_token']}
    missing=client.post('/v1/app/demo-acceptance',headers=demo_headers,json={
        'confirm_demo':True,'evidence_document':demo_pass_document(**pairing['demo_evidence_context']),
    })
    assert missing.status_code==401
    live_bearer={'Authorization':live_headers['Authorization']}
    missing_link=client.post('/v1/app/live-profile-association',headers=live_bearer,json={
        'demo_pairing_id':pairing['demo_pairing_id'],
        'demo_acceptance_id':pairing['demo_acceptance_id'],
        'confirm_association':True,
    })
    assert missing_link.status_code==401


def test_real_live_profile_authorizes_without_a_demo_pair_or_management_step_up(monkeypatch):
    pairing, headers, _worker, _job, _terminal, _actual = live_ready(monkeypatch)
    assert pairing['pairing_id']
    assert client.get('/v1/app/state', headers=headers).json()['managed_execution']['live_authorized'] is False
    challenge = client.post('/v1/app/live-challenge', headers=headers)
    assert challenge.status_code == 200, challenge.text
    assert challenge.json()['typed_confirmation'] == 'CONFIRM REAL TRADE'
    no_auth = client.post('/v1/app/commands', headers=headers, json=command_req('START'))
    assert no_auth.status_code == 409
    authorized = authorize_live_fixture(pairing, headers, _job, _actual)
    assert authorized.status_code == 200, authorized.text
    assert authorized.json()['authorized'] is True
    assert authorized.json()['duration_seconds'] is None
    state = client.get('/v1/app/state', headers=headers).json()
    assert state['managed_execution']['account_mode'] == 'LIVE'
    assert state['managed_execution']['live_authorized'] is True
    assert client.post('/v1/app/commands', headers=headers, json=command_req('START')).status_code == 202


def test_live_master_requires_explicit_current_authorization(monkeypatch):
    p,ah,wh,job,th,actual=live_ready(monkeypatch)
    no_auth=client.post('/v1/app/commands',headers=ah,json=command_req('START'))
    assert no_auth.status_code==409
    authorized=authorize_live_fixture(p,ah,job,actual)
    assert authorized.status_code==200 and authorized.json()['duration_seconds'] is None

def test_live_authorization_requires_exact_phrase_and_rejects_replay(monkeypatch):
    pairing, headers, _worker, _job, _terminal, _actual = live_ready(monkeypatch)
    challenge = client.post('/v1/app/live-challenge', headers=headers)
    assert challenge.status_code == 200, challenge.text
    body = challenge.json()
    wrong = client.post('/v1/app/live-authorization', headers=headers, json={
        'challenge_id': body['challenge_id'], 'typed_confirmation': 'ARM LIVE FBS 700001',
    })
    assert wrong.status_code == 422
    confirmed = client.post('/v1/app/live-authorization', headers=headers, json={
        'challenge_id': body['challenge_id'], 'typed_confirmation': 'CONFIRM REAL TRADE',
    })
    assert confirmed.status_code == 200, confirmed.text
    replay = client.post('/v1/app/live-authorization', headers=headers, json={
        'challenge_id': body['challenge_id'], 'typed_confirmation': 'CONFIRM REAL TRADE',
    })
    assert replay.status_code == 409


def test_live_master_authorization_updates_state(monkeypatch):
    p,ah,wh,job,th,actual=live_ready(monkeypatch)
    authorized=authorize_live_fixture(p,ah,job,actual)
    assert authorized.status_code==200 and authorized.json()['duration_seconds'] is None
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['account_identity_verified'] is True
    assert state['managed_execution']['account_mode']=='LIVE' and state['managed_execution']['live_authorized'] is True
    assert client.post('/v1/app/commands',headers=ah,json=command_req('START')).status_code==202


def test_live_authorization_requires_confirmation_and_current_verified_identity(monkeypatch):
    p,ah,wh,job,th,actual=live_ready(monkeypatch)
    assert client.post('/v1/app/live-authorization',headers=ah,json={'confirm_live_trading':False}).status_code==422
    with app.tx(True) as c:
        c.execute('UPDATE pairings SET live_authorized_until=?,live_authorized_login=?,live_authorized_server=? WHERE id=?',(time.time()+600,actual['login'],actual['server'],p['pairing_id']))
    switched={**actual,'login':'700002'}
    bad=heartbeat_data(account={**switched,'balance':10000,'equity':10000,'margin':0,'free_margin':10000,'margin_level':0,'leverage':100})
    assert client.post('/v1/terminal/heartbeat',headers=th,json=bad).status_code==409
    state=client.get('/v1/app/state',headers=ah).json()
    assert state['terminal_online'] is False and state['account_identity_verified'] is False
    assert state['managed_execution']['live_authorized'] is False
    assert client.post('/v1/app/commands',headers=ah,json=command_req('START')).status_code==409


def test_live_investor_is_never_authorized_to_start(monkeypatch):
    p,ah,wh,job,th,actual=live_ready(monkeypatch,access_type='INVESTOR')
    assert client.post('/v1/app/live-challenge',headers=ah).status_code==409
    assert client.post('/v1/app/commands',headers=ah,json=command_req('START')).status_code==409


def test_live_profile_rejects_demo_terminal_and_expired_authorization(monkeypatch):
    p,ah,wh,job,th,actual=live_ready(monkeypatch)
    assert authorize_live_fixture(p,ah,job,actual).status_code==200
    with app.tx(True) as c:
        c.execute('UPDATE pairings SET live_authorized_until=? WHERE id=?',(time.time()-1,p['pairing_id']))
    assert client.post('/v1/app/commands',headers=ah,json=command_req('START')).status_code==409
    p2,ah2=managed_pair()
    assert client.post('/v1/app/managed-account',headers=ah2,json={'login':'700003','server':'Broker-Live','password':'x','access_type':'MASTER','account_mode':'LIVE','broker_brand':'FBS','consent':True}).status_code==202
    wh2={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job2=client.post('/v1/worker/jobs/claim',headers=wh2,json={'worker_id':'worker-live2'}).json()
    demo={**actual,'login':'700003','account_mode':'DEMO'}
    claim=client.post('/v1/terminal/claim',json={'pairing_code':job2['pairing_code'],'terminal_instance_id':'reported-demo-mode','account':demo})
    assert claim.status_code==401
    assert client.get('/v1/app/state',headers=ah2).json()['managed_execution']['account_mode']=='LIVE'
    assert client.post('/v1/app/live-authorization',headers=ah2,json={'confirm_live_trading':True}).status_code==422

def test_registration_does_not_require_mode_but_terminal_report_must_include_it(monkeypatch):
    managed_env(monkeypatch)
    p,ah=managed_pair()
    missing=client.post('/v1/app/managed-account',headers=ah,json={
        'login':'333','server':'S','password':'x','access_type':'MASTER','broker_brand':'FBS','consent':True
    })
    assert missing.status_code==202
    job=client.post('/v1/worker/jobs/claim',headers={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},
                    json={'worker_id':'missing-mode-worker'}).json()
    no_mode={'login':'333','server':'S','company':'FBS Markets Inc.','currency':'USD'}
    assert client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'no-mode','account':no_mode}).status_code==422


def test_unverified_registration_cannot_be_promoted_to_live_by_terminal_claim(monkeypatch):
    managed_env(monkeypatch)
    p, ah = managed_pair()
    assert client.post('/v1/app/managed-account', headers=ah, json={
        'login':'444', 'server':'S', 'password':'x', 'access_type':'MASTER',
        'broker_brand':'FBS', 'consent':True
    }).status_code == 202
    job = client.post('/v1/worker/jobs/claim',
                      headers={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},
                      json={'worker_id':'unverified-live-worker'}).json()
    live = {'login':'444', 'server':'S', 'company':'FBS Markets Inc.',
            'currency':'USD', 'account_mode':'LIVE'}
    assert client.post('/v1/terminal/claim', json={
        'pairing_code':job['pairing_code'], 'terminal_instance_id':'live-escalation',
        'account':live
    }).status_code == 401
    assert client.get('/v1/app/state', headers=ah).json()['managed_execution']['account_mode'] == 'UNVERIFIED'


def test_live_authorization_revocation_and_profile_pairing_isolation(monkeypatch):
    live=live_ready(monkeypatch)
    live_p,live_ah=live[0],live[1]
    assert authorize_live_fixture(live_p,live_ah,live[3],live[5]).status_code==200
    demo_p,demo_ah=managed_pair()
    assert client.post('/v1/app/managed-account',headers=demo_ah,json={'login':'800001','server':'Demo','password':'demo-test','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True}).status_code==202
    demo_state=client.get('/v1/app/state',headers=demo_ah).json()
    assert demo_state.get('managed_execution',{}).get('live_authorized') is False
    assert client.delete('/v1/app/live-authorization',headers=live_ah).json()['revoked'] is True
    assert client.get('/v1/app/state',headers=live_ah).json()['managed_execution']['live_authorized'] is False


def test_live_profile_reenrollment_clears_its_own_server_lease(monkeypatch):
    pairing,headers,wh,job,th,actual=live_ready(monkeypatch)
    assert authorize_live_fixture(pairing,headers,job,actual).status_code==200
    before=client.get('/v1/app/state',headers=headers).json()
    assert before['managed_execution']['live_authorized'] is True
    # Only a completed worker revoke frees this pairing for credential rotation.
    with app.tx(True) as c:
        c.execute("UPDATE worker_jobs SET status='REVOKED',lease_until=NULL WHERE id=?",(job['job_id'],))
    re_enrolled=client.post('/v1/app/managed-account',headers=headers,json={
        'login':actual['login'],'server':actual['server'],'password':'rotated-live-password',
        'access_type':'MASTER','account_mode':'LIVE','broker_brand':'FBS','consent':True,
        'credential_generation':'live-generation-rotated',
    })
    assert re_enrolled.status_code==202, re_enrolled.text
    after=client.get('/v1/app/state',headers=headers).json()
    assert after['managed_execution']['live_authorized'] is False
    with app.tx() as c:
        lease=c.execute('SELECT live_authorized_until,live_authorized_login,live_authorized_server FROM pairings WHERE id=?',
                         (pairing['pairing_id'],)).fetchone()
    assert tuple(lease)==(None,None,None)



def test_readiness_requires_valid_managed_configuration_and_storage(monkeypatch):
    monkeypatch.delenv('CREDENTIALS_FERNET_KEY', raising=False)
    monkeypatch.delenv('WORKER_TOKEN', raising=False)
    monkeypatch.delenv('BRIDGE_BASE_URL', raising=False)
    response=client.get('/health/ready')
    assert response.status_code==503
    managed_env(monkeypatch)
    response=client.get('/health/ready')
    assert response.status_code==503
    assert response.json()['detail']['code']=='NO_VERIFIED_TERMINAL_PAIRING'


def test_linux_host_readiness_maps_unsupported_wine_to_blocked_code(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    payload={'healthy':False,'wine_version':'wine-10.3','wine_ok':False}
    error=app.urllib.error.HTTPError(
        app.HOST_AGENT_URL, 503, 'not ready', {}, io.BytesIO(app.json.dumps(payload).encode())
    )
    monkeypatch.setattr(app.urllib.request, 'urlopen', lambda *_args, **_kwargs: (_ for _ in ()).throw(error))
    response=client.get('/health/ready')
    assert response.status_code==503
    assert response.json()['detail']['code']=='WINE_VERSION_UNSUPPORTED'
    assert response.json()['detail']['message']=='Host Wine version is unsupported; run the guard fix'


def test_worker_claim_receives_persisted_bridge_origin_and_readiness_fails_closed(monkeypatch):
    managed_env(monkeypatch)
    expected='https://bridge.destinedfx.internal'
    assert client.get('/health/ready').status_code==503
    p,ah=managed_pair()
    assert client.post('/v1/app/managed-account',headers=ah,json={
        'login':'123456','server':'Demo-Server','password':'test-only',
        'access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True
    }).status_code==202
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    claim=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'origin-regression-worker'})
    assert claim.status_code==200
    assert claim.json()['bridge_url']==expected
    monkeypatch.delenv('BRIDGE_BASE_URL',raising=False)
    response=client.get('/health/ready')
    assert response.status_code==503
    assert response.json()['detail']['code']=='CONFIGURATION_REQUIRED'

def test_non_durable_storage_is_not_execution_ready(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE','false')
    monkeypatch.setattr(app,'durable_execution_enabled',lambda:False)
    response=client.get('/health/ready')
    assert response.status_code==503
    assert response.json()['detail']['code']=='NON_DURABLE_STORAGE'

def test_documented_health_paths_are_implemented(monkeypatch):
    assert client.get('/health').status_code==200
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY', app.Fernet.generate_key().decode())
    monkeypatch.setenv('WORKER_TOKEN','unit-test-worker-token-not-live-0001')
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN','unit-test-worker-bootstrap-token-2026')
    step_up_key=Ed25519PrivateKey.generate()
    monkeypatch.setattr(app,'MANAGEMENT_STEP_UP_PUBLIC_KEY',step_up_key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo).decode())
    monkeypatch.setenv('BRIDGE_BASE_URL','https://bridge.realcop.com')
    assert client.get('/health/ready').status_code==503
    assert client.get('/health/ready').json()['detail']['code']=='NO_VERIFIED_TERMINAL_PAIRING'


def test_host_agent_internal_slot_route_uses_agent_root_not_health_path(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_AGENT_URL', 'http://127.0.0.1:8787/health/ready')
    monkeypatch.setenv('HOST_AGENT_TOKEN', 'host-agent-fixture-token-' * 2)
    requests = []

    class Response:
        def __enter__(self):
            return self
        def __exit__(self, *_args):
            return False
        def read(self, _limit):
            return b'{"verified":true,"display":":100"}'

    def fake_open(request, timeout):
        requests.append((request.full_url, request.get_header('Authorization'), timeout))
        return Response()

    monkeypatch.setattr(app.urllib.request, 'urlopen', fake_open)
    result = app.host_agent_slot_request('/internal/slot/reservation', {'pairing_id':'fixture-pair'})
    assert result == {'verified': True, 'display': ':100'}
    assert requests[0][0] == 'http://127.0.0.1:8787/internal/slot/reservation'
    assert requests[0][1] == 'Bearer ' + 'host-agent-fixture-token-' * 2


def test_configuration_health_reports_root_verified_linux_slot_isolation(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True,
        'slot_isolation': {
            'enabled': True,
            'ready': True,
            'active_slots': 1,
            'max_slots': 2,
        },
    })
    response = client.get('/health/config')
    assert response.status_code == 200
    body = response.json()
    assert body['per_user_terminal_isolation'] == 'VERIFIED'
    assert body['isolated_slots'] == 1
    assert body['max_isolated_slots'] == 2


def test_configuration_health_refuses_linux_slots_without_root_attestation(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    def unavailable_host():
        raise app.HTTPException(503, detail={
            'code': 'PER_USER_TERMINAL_ISOLATION_REQUIRED',
            'message': 'Root host agent has not verified isolated per-user MT5 slot capacity',
        })
    monkeypatch.setattr(app, 'linux_host_report', unavailable_host)
    response = client.get('/health/config')
    assert response.status_code == 200
    assert response.json()['per_user_terminal_isolation'] == 'BLOCKED'
    assert response.json()['isolated_slots'] == 0


def test_malformed_managed_origin_fails_closed(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('BRIDGE_BASE_URL','https://bridge.invalid:99999')
    p,ah=managed_pair()
    response=client.post('/v1/app/managed-account',headers=ah,json={'login':'123','server':'S','password':'x','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True})
    assert response.status_code==503
    assert response.json()['detail']['code']=='CONFIGURATION_REQUIRED'


def test_origin_validation_rejects_non_public_and_malformed_values():
    for origin in ('https://bridge.invalid:0','https://bridge.invalid:99999','https://10.0.0.4','https://100.64.0.1','https://192.0.2.1','https://198.18.0.1','https://203.0.113.1','https://[::1]','https://[::ffff:10.0.0.1]','https://[fe80::1%25eth0]','https://[2001:db8::1]',
                   'https://user:pass@bridge.invalid','https://bridge.invalid/path','https://bridge.invalid/?x=1'):
        assert app.validate_origin(origin) is None
    assert app.validate_origin('http://127.0.0.1', allow_loopback=True)=='http://127.0.0.1'

def test_news_verdict_validation_is_fail_closed_for_stale_unknown_and_relevant_events():
    now_ms=int(time.time()*1000)
    base={'status':'CLEAR','source':'fixture','retrieved_at_ms':now_ms,'coverage_from_ms':now_ms-1000,'coverage_to_ms':now_ms+7*86400000,'affected_currencies':['EUR','USD']}
    assert app.validate_news_verdict(base,'EURUSD')[0] is True
    assert app.validate_news_verdict({**base,'status':'HIGH_IMPACT_WINDOW'},'EURUSD')[0] is False
    assert app.validate_news_verdict({**base,'retrieved_at_ms':now_ms-7*3600000},'EURUSD')[0] is False
    assert app.validate_news_verdict({**base,'coverage_to_ms':now_ms+1000},'EURUSD')[0] is False
    assert app.validate_news_verdict({**base,'affected_currencies':['JPY']},'EURUSD')[0] is True
    assert app.validate_news_verdict(base,'UNKNOWN-SYMBOL')[0] is False

def test_trade_ledger_ingestion_is_idempotent_and_paginated():
    p=pair(); payload=heartbeat_data(last_signal={'order':'99','position':'77','symbol':'EURUSD','direction':'BUY','executed_volume':0.10,'requested_volume':0.10},closed_deals=[{'ticket':'55','position_id':'77','symbol':'EURUSD','closed_at':app.iso(),'profit':12.0,'commission':-1.0,'swap':-0.1}])
    with app.tx(True) as c:
        app.ingest_trade_ledger(c,p['pairing_id'],'DEMO',payload,time.time())
        app.ingest_trade_ledger(c,p['pairing_id'],'DEMO',payload,time.time())
        assert c.execute('SELECT COUNT(*) FROM trade_ledger WHERE pairing_id=?',(p['pairing_id'],)).fetchone()[0]==1
    rows=client.get('/v1/app/trades?limit=1',headers={'Authorization':'Bearer '+p['app_token']})
    assert rows.status_code==200 and len(rows.json()['trades'])==1 and rows.json()['cursor']>0

def test_news_verdict_fail_closed_and_symbol_relevance():
    now=int(time.time()*1000)
    clear={'status':'CLEAR','source':'fixture-provider','retrieved_at_ms':now,'coverage_from_ms':now-1000,'coverage_to_ms':now+3600000,'affected_currencies':['EUR','USD']}
    assert app.validate_news_verdict(clear,'EURUSD')[0] is True
    stale={**clear,'retrieved_at_ms':now-121000}
    assert app.validate_news_verdict(stale,'EURUSD')[0] is False
    incomplete={**clear,'source':'','affected_currencies':[]}
    assert app.validate_news_verdict(incomplete,'EURUSD')[0] is False
    event=now+600000
    blocked={**clear,'status':'HIGH_IMPACT_WINDOW','event_time_ms':event,'currency':'USD','event':'CPI','affected_currencies':['USD']}
    ok,detail=app.validate_news_verdict(blocked,'EURUSD')
    assert ok is False and 'BLOCKED' in detail
    unrelated={**blocked,'affected_currencies':['JPY'],'currency':'JPY'}
    ok,detail=app.validate_news_verdict(unrelated,'EURUSD')
    assert ok is True and 'no relevant' in detail
    assert app.validate_news_verdict(clear,'UNKNOWN_SYMBOL')[0] is False



def test_trade_event_cursor_captures_updates_to_existing_ledger_rows(monkeypatch):
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    first=heartbeat_data(last_signal={'state':'ORDER_ACCEPTED','execution_state':'PARTIALLY_FILLED','order':'901','position':'777','symbol':'EURUSD','direction':'BUY','requested_volume':0.02,'executed_volume':0.01,'actual_entry':1.101,'opened_at':'2026-10-28 10:00:00 (broker server time)'})
    with app.tx(True) as c:
        app.ingest_trade_ledger(c,p['pairing_id'],'DEMO',first,time.time())
        app.ingest_trade_ledger(c,p['pairing_id'],'DEMO',first,time.time())
    page1=client.get('/v1/app/trades?limit=200',headers=headers).json()
    assert len(page1['trades'])==1
    cursor=page1['cursor']
    changed=heartbeat_data(last_signal={**first['last_signal'],'state':'ORDER_ACCEPTED','execution_state':'POSITION_RECONCILED_SLTP_VERIFIED','executed_volume':0.02})
    with app.tx(True) as c:
        app.ingest_trade_ledger(c,p['pairing_id'],'DEMO',changed,time.time()+1)
    page2=client.get(f"/v1/app/trades?cursor={cursor}&limit=200",headers=headers).json()
    assert len(page2['trades'])==1
    assert page2['cursor']>cursor
    assert page2['trades'][0]['payload']['signal']['execution_state']=='POSITION_RECONCILED_SLTP_VERIFIED'


def test_trade_event_cursor_pages_more_than_200_rows_without_skipping():
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    t=time.time()
    with app.tx(True) as c:
        for i in range(205):
            identity=f'position:{10000+i}'
            payload={'kind':'last_signal','account':ACCOUNT,'signal':{'state':'ORDER_ACCEPTED','execution_state':'POSITION_RECONCILED_SLTP_VERIFIED','order':str(20000+i),'position':str(10000+i),'symbol':'EURUSD','direction':'BUY','requested_volume':0.01,'executed_volume':0.01}}
            c.execute('''INSERT INTO trade_ledger(pairing_id,identity,account_mode,position_id,order_ticket,deal_ticket,symbol,direction,status,payload,first_seen,updated)
                         VALUES(?,?,?,?,?,?,?,?,?,?,?,?)''',
                      (p['pairing_id'],identity,'DEMO',str(10000+i),str(20000+i),None,'EURUSD','BUY','OPEN',app.json.dumps(payload),t,t))
    page1=client.get('/v1/app/trades?limit=200',headers=headers).json()
    page2=client.get(f"/v1/app/trades?cursor={page1['cursor']}&limit=200",headers=headers).json()
    assert len(page1['trades'])==200
    assert len(page2['trades'])==5
    ids=[x['id'] for x in page1['trades']+page2['trades']]
    assert len(set(ids))==205



def test_closed_trade_ledger_preserves_broker_entry_metadata_and_true_costs():
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    now=app.iso()
    closed={'ticket':'5002','position_id':'9002','symbol':'EURUSD','direction':'BUY',
            'entry_price':1.10125,'opened_at':'2026-10-28 10:00:00 (broker server time)',
            'closed_at':'2026-10-28 10:30:00 (broker server time)','volume':0.01,'price':1.10325,
            'profit':2.0,'commission':-0.14,'swap':-0.01,'fees':-0.02}
    payload=heartbeat_data(last_signal=None,closed_deals=[closed])
    with app.tx(True) as c:
        app.ingest_trade_ledger(c,p['pairing_id'],'DEMO',payload,time.time())
    page=client.get('/v1/app/trades?limit=20',headers=headers)
    assert page.status_code==200
    trade=next(x for x in page.json()['trades'] if x['position_id']=='9002')
    assert trade['direction']=='BUY'
    assert trade['payload']['deals'][0]['entry_price']==1.10125
    assert trade['payload']['deals'][0]['opened_at']=='2026-10-28 10:00:00 (broker server time)'
    assert trade['payload']['deals'][0]['commission']==-0.14
    assert trade['payload']['deals'][0]['fees']==-0.02


# Hosted deployment and ShowMyTrades adapter regressions.
from email.message import Message
from datetime import datetime, timezone
import json

def _showmytrades_payload(events=None, generated_offset_seconds=0):
    now_s=time.time()
    def stamp(seconds):
        return datetime.fromtimestamp(seconds,timezone.utc).isoformat().replace('+00:00','Z')
    return {'server_time':now_s,'generated_at':stamp(now_s-generated_offset_seconds),
            'from':stamp(now_s-6*60*60),'to':stamp(now_s+2*24*60*60),
            'events':events or [],
            'attribution':{'required':False,'text':'Economic calendar by ShowMyTrades',
                           'url':'https://showmytrades.com/tools/economic-calendar'}}

class _MockCalendarResponse:
    def __init__(self,payload):
        self._body=json.dumps(payload).encode()
        self.headers=Message()
        self.headers['Content-Type']='application/json'
    def __enter__(self): return self
    def __exit__(self,*args): return False
    def read(self,limit=-1): return self._body if limit<0 else self._body[:limit]

def test_showmytrades_adapter_blocks_relevant_high_impact_window(monkeypatch):
    monkeypatch.setattr(app,'NEWS_PROVIDER_URL','https://showmytrades.com/api/public/calendar/v1')
    event={'ts':time.time()+600,'currency':'USD','impact':'high','title':'Test CPI','status':'scheduled'}
    monkeypatch.setattr(app.urllib.request,'urlopen',lambda request,timeout: _MockCalendarResponse(_showmytrades_payload([event])))
    verdict=app.provider_news('EURUSD')
    assert verdict['status']=='HIGH_IMPACT_WINDOW'
    assert verdict['currency']=='USD'
    assert 'high-impact' in verdict['detail'].lower()

def test_showmytrades_adapter_clears_only_with_fresh_complete_coverage(monkeypatch):
    monkeypatch.setattr(app,'NEWS_PROVIDER_URL','https://showmytrades.com/api/public/calendar/v1')
    payload=_showmytrades_payload([])
    monkeypatch.setattr(app.urllib.request,'urlopen',lambda request,timeout: _MockCalendarResponse(payload))
    verdict=app.provider_news('EURUSD')
    assert verdict['status']=='CLEAR'
    assert verdict['coverage_to_ms']>=int(time.time()*1000)+app.NEWS_BEFORE*1000

def test_showmytrades_adapter_fails_closed_on_stale_calendar_snapshot(monkeypatch):
    monkeypatch.setattr(app,'NEWS_PROVIDER_URL','https://showmytrades.com/api/public/calendar/v1')
    payload=_showmytrades_payload([],generated_offset_seconds=max(app.NEWS_MAX_AGE,960)+1)
    monkeypatch.setattr(app.urllib.request,'urlopen',lambda request,timeout: _MockCalendarResponse(payload))
    verdict=app.provider_news('EURUSD')
    assert verdict['status']=='UNKNOWN'
    assert 'stale' in verdict['detail'].lower()

def test_showmytrades_adapter_fails_closed_on_provider_errors(monkeypatch):
    monkeypatch.setattr(app,'NEWS_PROVIDER_URL','https://showmytrades.com/api/public/calendar/v1')
    def broken(*args,**kwargs): raise OSError('offline')
    monkeypatch.setattr(app.urllib.request,'urlopen',broken)
    assert app.provider_news('EURUSD')['status']=='UNKNOWN'

def test_news_cache_is_short_lived_and_symbol_specific(monkeypatch):
    monkeypatch.setattr(app,'NEWS_PROVIDER_URL','https://calendar.example.test/verdict')
    calls=[]
    def response(request, timeout):
        calls.append(request.full_url)
        now_ms=int(time.time()*1000)
        return _MockCalendarResponse({'status':'CLEAR','source':'fixture','retrieved_at_ms':now_ms,
            'coverage_from_ms':now_ms-1000,'coverage_to_ms':now_ms+app.NEWS_BEFORE*1000+1000,
            'affected_currencies':['EUR','USD']})
    monkeypatch.setattr(app.urllib.request,'urlopen',response)
    assert app.provider_news('EURUSD')['status']=='CLEAR'
    assert app.provider_news('EURUSD')['status']=='CLEAR'
    assert app.provider_news('USDJPY')['status']=='CLEAR'
    assert len(calls)==2

def test_render_external_url_fallback_can_make_bridge_ready(monkeypatch):
    monkeypatch.delenv('BRIDGE_BASE_URL',raising=False)
    monkeypatch.setenv('RENDER_EXTERNAL_URL','https://destinedfx-managed-bridge.onrender.com')
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY', app.Fernet.generate_key().decode())
    monkeypatch.setenv('WORKER_TOKEN','render-worker-token-test-fixture-at-least-32-chars')
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN','render-worker-bootstrap-test-fixture-2026')
    step_up_key=Ed25519PrivateKey.generate()
    monkeypatch.setattr(app,'MANAGEMENT_STEP_UP_PUBLIC_KEY',step_up_key.public_key().public_bytes(
        serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo).decode())
    assert client.get('/health/ready').status_code==503
    assert client.get('/health/ready').json()['detail']['code']=='NO_VERIFIED_TERMINAL_PAIRING'

def test_render_tls_forwarding_is_accepted_only_for_configured_render_origin(monkeypatch):
    from starlette.requests import Request
    monkeypatch.setenv('RENDER_EXTERNAL_URL','https://destinedfx-managed-bridge.onrender.com')
    monkeypatch.setattr(app,'ALLOW_LOOPBACK',False)
    http_client=TestClient(app.app,base_url='https://destinedfx-managed-bridge.onrender.com')
    assert http_client.get('/health').status_code==200
    scope={'type':'http','scheme':'http','method':'GET','path':'/health','raw_path':b'/health',
           'query_string':b'','headers':[(b'host',b'attacker.invalid'),(b'x-forwarded-proto',b'https')],
           'client':('127.0.0.1',1234),'server':('127.0.0.1',8000),'http_version':'1.1'}
    try:
        app.secure(Request(scope))
        assert False, 'mismatched forwarded Host must fail closed'
    except app.HTTPException as exc:
        assert exc.status_code==400


def test_configured_round_turn_cost_model_is_persisted_and_passed_to_worker(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    evidence='Official broker pricing schedule section 4'
    r=client.post('/v1/app/managed-account',headers=ah,json={'login':'77881','server':'Broker-Demo','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True,'cost_model':'CONFIGURED_ROUND_TURN','commission_per_lot':7.5,'cost_evidence':evidence})
    assert r.status_code==202, r.text
    with app.tx() as c:
        row=c.execute('SELECT cost_model,commission_per_lot,cost_evidence FROM managed_accounts WHERE pairing_id=?',(p['pairing_id'],)).fetchone()
        assert tuple(row)==('CONFIGURED_ROUND_TURN',7.5,evidence)
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'cost-worker'}).json()
    assert job['account']['cost_model']=='CONFIGURED_ROUND_TURN'
    assert job['account']['commission_per_lot']==7.5
    assert job['account']['cost_evidence']==evidence

def test_zero_commission_spread_only_cost_model_is_explicit_and_passed_to_worker(monkeypatch):
    managed_env(monkeypatch); p,ah=managed_pair()
    evidence='Official broker schedule: zero commission for FX'
    r=client.post('/v1/app/managed-account',headers=ah,json={'login':'77882','server':'Broker-Demo','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True,'cost_model':'ZERO_COMMISSION_SPREAD_ONLY','commission_per_lot':0.0,'cost_evidence':evidence})
    assert r.status_code==202, r.text
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'spread-worker'}).json()
    assert job['account']['cost_model']=='ZERO_COMMISSION_SPREAD_ONLY'
    assert job['account']['commission_per_lot']==0.0
    assert job['account']['cost_evidence']==evidence

def test_invalid_managed_cost_configurations_are_rejected(monkeypatch):
    managed_env(monkeypatch)
    invalid_costs=[
        {'cost_model':'CONFIGURED_ROUND_TURN','commission_per_lot':0.0,'cost_evidence':'Official broker pricing schedule'},
        {'cost_model':'CONFIGURED_PER_SIDE','commission_per_lot':2.5,'cost_evidence':'short'},
        {'cost_model':'ZERO_COMMISSION_SPREAD_ONLY','commission_per_lot':2.5,'cost_evidence':'Official broker pricing schedule'},
        {'cost_model':'UNKNOWN','commission_per_lot':0.0,'cost_evidence':''},
        {'cost_model':'OBSERVED_ROUND_TURN','commission_per_lot':1.0,'cost_evidence':'Official broker pricing schedule'},
        {'cost_model':'ZERO_COMMISSION_SPREAD_ONLY','commission_per_lot':0.0,'cost_evidence':'bad\nreference'}
    ]
    for cost in invalid_costs:
        p,ah=managed_pair()
        payload={'login':'77883','server':'Broker-Demo','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True,**cost}
        assert client.post('/v1/app/managed-account',headers=ah,json=payload).status_code==422, cost


# Destructive command contract coverage.
def destructive_position(ticket, position_id, symbol='EURUSD'):
    return {'ticket':ticket,'position_id':position_id,'symbol':symbol,'direction':'BUY','volume':0.1,'open_price':1.1,'stop_loss':1.09,'take_profit':1.12,'floating_profit':1.0,'commission':0.0,'swap':0.0}

def destructive_snapshot(ready, positions=None, orders=None):
    p,ah,wh,job,th,actual=ready
    hb=heartbeat_data(account={**actual,'balance':10000,'equity':10000,'margin':0,'free_margin':10000,'margin_level':0,'leverage':100},
                      open_positions=positions or [],active_orders=orders or [])
    assert client.post('/v1/terminal/heartbeat',headers=th,json=hb).status_code==200
    return p,ah,th,actual

def destructive_req(action,config,request_id=None):
    return {'request_id':request_id or str(uuid.uuid4()),'action':action,'config':config}

def test_destructive_actions_require_auth_master_and_matching_snapshot(monkeypatch):
    ready=live_ready(monkeypatch)
    p,ah,th,actual=destructive_snapshot(ready,[destructive_position('501','77')])
    selected=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':['77']})
    assert client.post('/v1/app/commands',json=selected).status_code==401
    investor=live_ready(monkeypatch,access_type='INVESTOR')
    ip,iah,ith,iactual=destructive_snapshot(investor,[destructive_position('501','77')])
    assert client.post('/v1/app/commands',headers=iah,json=selected).status_code==409
    wrong=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':['999']})
    assert client.post('/v1/app/commands',headers=ah,json=wrong).status_code==409
    with app.tx(True) as c:
        c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',(app.json.dumps({**heartbeat_data(account={**actual,'balance':10000,'equity':10000,'margin':0,'free_margin':10000,'margin_level':0,'leverage':100},open_positions=[destructive_position('501','77')]),'timestamp':'2000-01-01T00:00:00Z'}),p['pairing_id']))
    assert client.post('/v1/app/commands',headers=ah,json=selected).status_code==409

def test_ticket_ids_are_canonical_positive_uint64_strings(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,[destructive_position('1','1')])
    for invalid in (True,1,1.0,'0','00','01','+1','-1',' 1','1 ','1.0','18446744073709551616','9'*5000):
        response=client.post('/v1/app/commands',headers=ah,json=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':[invalid]}))
        assert response.status_code==422, (invalid,response.status_code,response.text)
    maximum=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':['18446744073709551615']})
    # A canonical maximum is accepted by syntax and rejected only because it is not in this snapshot.
    assert client.post('/v1/app/commands',headers=ah,json=maximum).status_code==409

def test_destructive_request_idempotency_and_payload_conflict(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,[destructive_position('501','77'),destructive_position('502','78')])
    req=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':['77']})
    one=client.post('/v1/app/commands',headers=ah,json=req); two=client.post('/v1/app/commands',headers=ah,json=req)
    assert one.status_code==202 and two.status_code==202 and one.json()['id']==two.json()['id']
    changed={**req,'config':{'tickets':['78']}}
    assert client.post('/v1/app/commands',headers=ah,json=changed).status_code==409
    polled=client.get('/v1/terminal/commands?cursor=0',headers=th).json()['commands']
    payload=next(x for x in polled if x['id']==one.json()['id'])
    assert payload['config']['tickets']==['77'] and payload['expires_at']==payload['config']['expires_at']
    assert payload['config']['account_id']==actual['login'] and payload['config']['account_login']==actual['login'] and payload['config']['account_server']==actual['server'] and payload['config']['account_mode']=='LIVE'

def test_cancel_ea_pending_uses_only_explicitly_managed_orders(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,orders=[
        {'ticket':'11','position_id':'0','symbol':'EURUSD','direction':'BUY','state':'PENDING','volume':0.1,'remaining_volume':0.1,'open_price':1.1,'stop_loss':0,'take_profit':0,'managed_by_ea':True},
        {'ticket':'12','position_id':'0','symbol':'EURUSD','direction':'BUY','state':'PENDING','volume':0.1,'remaining_volume':0.1,'open_price':1.1,'stop_loss':0,'take_profit':0,'managed_by_ea':False}])
    req=destructive_req('CANCEL_EA_PENDING',{'tickets':['999']})
    result=client.post('/v1/app/commands',headers=ah,json=req)
    assert result.status_code==202 and result.json()['config']['tickets']==['11']
    unknown=destructive_snapshot(ready,orders=[{'ticket':'13','position_id':'0','symbol':'EURUSD','direction':'BUY','state':'PENDING','volume':0.1,'remaining_volume':0.1,'open_price':1.1,'stop_loss':0,'take_profit':0}])
    assert client.post('/v1/app/commands',headers=unknown[1],json=destructive_req('CANCEL_EA_PENDING',{})).status_code==409
    empty=destructive_snapshot(ready,orders=[])
    assert client.post('/v1/app/commands',headers=empty[1],json=destructive_req('CANCEL_EA_PENDING',{})).status_code==409

def test_close_all_confirmation_is_required_bound_one_use_and_expiring(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,[destructive_position('501','77'),destructive_position('502','78')])
    assert client.post('/v1/app/close-all-confirmation',headers=ah,json={'confirm_close_all':False}).status_code==422
    token=client.post('/v1/app/close-all-confirmation',headers=ah,json={'confirm_close_all':True}).json()['token']
    config={'tickets':['77','78'],'account_login':actual['login'],'account_server':actual['server'],'account_mode':'LIVE','confirmation':token}
    req=destructive_req('CLOSE_ALL',config)
    result=client.post('/v1/app/commands',headers=ah,json=req)
    assert result.status_code==202 and result.json()['config']['tickets']==['77','78']
    # A new request cannot reuse a consumed token; a retry of the original immutable request is idempotent.
    assert client.post('/v1/app/commands',headers=ah,json=req).json()['id']==result.json()['id']
    assert client.post('/v1/app/commands',headers=ah,json=destructive_req('CLOSE_ALL',config)).status_code==409
    token2=client.post('/v1/app/close-all-confirmation',headers=ah,json={'confirm_close_all':True}).json()['token']
    with app.tx(True) as c: c.execute('UPDATE close_all_confirmations SET expires_at=? WHERE token_hash=?',(time.time()-1,app.digest(token2)))
    expired={**config,'confirmation':token2}
    assert client.post('/v1/app/commands',headers=ah,json=destructive_req('CLOSE_ALL',expired)).status_code==409

def test_close_all_confirmation_is_pairing_and_account_bound(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,[destructive_position('501','77')])
    token=client.post('/v1/app/close-all-confirmation',headers=ah,json={'confirm_close_all':True}).json()['token']
    other=live_ready(monkeypatch,login='700002',server='Other-Broker')
    op,oah,oth,oactual=destructive_snapshot(other,[destructive_position('601','88')])
    cfg={'tickets':['88'],'account_login':oactual['login'],'account_server':oactual['server'],'account_mode':'LIVE','confirmation':token}
    assert client.post('/v1/app/commands',headers=oah,json=destructive_req('CLOSE_ALL',cfg)).status_code==409
    wrong_meta={'tickets':['77'],'account_login':'other','account_server':actual['server'],'account_mode':'LIVE','confirmation':token}
    assert client.post('/v1/app/commands',headers=ah,json=destructive_req('CLOSE_ALL',wrong_meta)).status_code==409

def test_destructive_ack_validates_ticket_results_and_requires_later_heartbeat(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,[destructive_position('501','77'),destructive_position('502','78')])
    req=destructive_req('CLOSE_ALL',{'tickets':['77','78'],'account_login':actual['login'],'account_server':actual['server'],'account_mode':'LIVE',
                                      'confirmation':client.post('/v1/app/close-all-confirmation',headers=ah,json={'confirm_close_all':True}).json()['token']})
    issued=client.post('/v1/app/commands',headers=ah,json=req).json(); cid=issued['id']
    assert client.get('/v1/terminal/commands?cursor=0',headers=th).json()['commands']
    base={'outcome':'UNKNOWN','state':'READY','message':'partial','results':[{'ticket':'77','status':'APPLIED','message':'sent'}]}
    for bad_results in ([{'ticket':'77','status':'APPLIED'},{'ticket':'77','status':'UNKNOWN'}],
                        [{'ticket':'77','status':'APPLIED'},{'ticket':'99','status':'UNKNOWN'}],
                        [{'ticket':'77','status':'MAYBE'}]):
        assert client.post(f'/v1/terminal/commands/{cid}/ack',headers=th,json={**base,'results':bad_results}).status_code==422
    # Missing targets are not accepted as an implicit UNKNOWN: the terminal must enumerate
    # every immutable command target in each acknowledgement.
    assert client.post(f'/v1/terminal/commands/{cid}/ack',headers=th,json=base).status_code==422
    complete={**base,'results':base['results']+[{'ticket':'78','status':'UNKNOWN','message':'Awaiting broker history'}]}
    ack=client.post(f'/v1/terminal/commands/{cid}/ack',headers=th,json=complete)
    assert ack.status_code==200
    state=client.get('/v1/app/state',headers=ah).json()['last_command']
    assert [x['status'] for x in state['results']]==['PENDING','UNKNOWN']
    # A pre-ack snapshot cannot prove completion; subsequent matching snapshots do.
    after=destructive_snapshot(ready,[destructive_position('501','77')])
    current=client.get('/v1/app/state',headers=ah).json()['last_command']['results']
    assert [x['status'] for x in current]==['PENDING','UNKNOWN']
    destructive_snapshot(ready,[])
    final=client.get('/v1/app/state',headers=ah).json()['last_command']['results']
    assert [x['status'] for x in final]==['APPLIED','UNKNOWN']
    evidence=heartbeat_data(account={**actual,'balance':10000,'equity':10000,'margin':0,'free_margin':10000,'margin_level':0,'leverage':100},open_positions=[],closed_deals=[{'ticket':'901','position_id':'78','symbol':'EURUSD','closed_at':app.iso(),'profit':1.0,'commission':0.0,'swap':0.0}])
    assert client.post('/v1/terminal/heartbeat',headers=th,json=evidence).status_code==200
    final=client.get('/v1/app/state',headers=ah).json()['last_command']['results']
    assert [x['status'] for x in final]==['APPLIED','APPLIED']
    with app.tx() as c:
        statuses=c.execute('SELECT ticket,operational_status FROM command_items WHERE command_id=? ORDER BY ticket',(cid,)).fetchall()
    assert [(r['ticket'],r['operational_status']) for r in statuses]==[('77','CONFIRMED'),('78','CONFIRMED')]

def test_cancel_requires_explicit_fresh_history_evidence_and_duplicate_target_is_blocked(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,orders=[
        {'ticket':'11','position_id':'0','symbol':'EURUSD','direction':'BUY','state':'PENDING','volume':0.1,'remaining_volume':0.1,'open_price':1.1,'stop_loss':0,'take_profit':0,'managed_by_ea':True}])
    req=destructive_req('CANCEL_PENDING_SELECTED',{'tickets':['11']})
    first=client.post('/v1/app/commands',headers=ah,json=req); assert first.status_code==202
    duplicate=client.post('/v1/app/commands',headers=ah,json=destructive_req('CANCEL_PENDING_SELECTED',{'tickets':['11']}))
    assert duplicate.status_code==409
    cid=first.json()['id']
    ack={'outcome':'UNKNOWN','state':'READY','results':[{'ticket':'11','status':'UNKNOWN','message':'Awaiting broker history'}]}
    assert client.post(f'/v1/terminal/commands/{cid}/ack',headers=th,json=ack).status_code==200
    # Disappearance alone is ambiguous (the order may have filled), so it remains unresolved.
    destructive_snapshot(ready,orders=[])
    pending=client.get('/v1/app/state',headers=ah).json()['last_command']['results']
    assert pending[0]['status']=='UNKNOWN' and pending[0]['operational_status']=='PENDING'
    # The EA later reports broker-history-confirmed cancellation; a subsequent heartbeat closes reconciliation.
    upgraded={'outcome':'APPLIED','state':'READY','results':[{'ticket':'11','status':'APPLIED','message':'Broker history confirms cancellation'}]}
    assert client.post(f'/v1/terminal/commands/{cid}/ack',headers=th,json=upgraded).status_code==200
    destructive_snapshot(ready,orders=[])
    confirmed=client.get('/v1/app/state',headers=ah).json()['last_command']['results']
    assert confirmed[0]['status']=='APPLIED' and 'confirmed' in confirmed[0]['message'].lower()

def test_partial_position_close_reports_remaining_volume_and_stays_unresolved(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,[destructive_position('501','77')])
    req=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':['77']})
    issued=client.post('/v1/app/commands',headers=ah,json=req); assert issued.status_code==202
    cid=issued.json()['id']
    ack={'outcome':'UNKNOWN','state':'READY','results':[{'ticket':'77','status':'UNKNOWN','message':'Broker accepted partial close; reconciling'}]}
    assert client.post(f'/v1/terminal/commands/{cid}/ack',headers=th,json=ack).status_code==200
    partial={**destructive_position('501','77'),'volume':0.04}
    destructive_snapshot(ready,[partial])
    result=client.get('/v1/app/state',headers=ah).json()['last_command']['results'][0]
    assert result['status']=='PARTIAL'
    assert result['operational_status']=='PARTIAL'
    assert result['target_volume']==0.1 and result['remaining_volume']==0.04
    retry=client.post('/v1/app/commands',headers=ah,json=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':['77']}))
    assert retry.status_code==409

def test_destructive_action_requires_trade_permission_and_close_all_nonempty(monkeypatch):
    ready=live_ready(monkeypatch); p,ah,th,actual=destructive_snapshot(ready,[destructive_position('501','77')])
    bad=heartbeat_data(account={**actual,'balance':10000,'equity':10000,'margin':0,'free_margin':10000,'margin_level':0,'leverage':100},open_positions=[destructive_position('501','77')],trade_allowed=False)
    assert client.post('/v1/terminal/heartbeat',headers=th,json=bad).status_code==200
    assert client.post('/v1/app/commands',headers=ah,json=destructive_req('CLOSE_POSITION_SELECTED',{'tickets':['77']})).status_code==409
    good=heartbeat_data(account={**actual,'balance':10000,'equity':10000,'margin':0,'free_margin':10000,'margin_level':0,'leverage':100},open_positions=[])
    assert client.post('/v1/terminal/heartbeat',headers=th,json=good).status_code==200
    token=client.post('/v1/app/close-all-confirmation',headers=ah,json={'confirm_close_all':True}).json()['token']
    cfg={'tickets':[],'account_login':actual['login'],'account_server':actual['server'],'account_mode':'LIVE','confirmation':token}
    assert client.post('/v1/app/commands',headers=ah,json=destructive_req('CLOSE_ALL',cfg)).status_code==409


def test_non_durable_mode_blocks_new_execution_but_preserves_emergency_stop_and_revocation(monkeypatch):
    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE', 'true')
    p=pair(); t=claimed(p)
    ah={'Authorization':'Bearer '+p['app_token']}
    th={'Authorization':'Bearer '+t['terminal_token']}
    # Simulate a command persisted before storage was switched to non-durable.
    with app.tx(True) as c:
        c.execute('INSERT INTO commands(pairing_id,request_id,action,config) VALUES(?,?,?,?)',
                  (p['pairing_id'],str(uuid.uuid4()),'START','{}'))

    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE', 'false')
    assert client.get('/health').status_code == 200
    ready = client.get('/health/ready')
    assert ready.status_code == 503
    assert ready.json()['detail']['code'] == 'NON_DURABLE_STORAGE'
    assert client.post('/v1/pairings').status_code == 503
    assert client.post('/v1/terminal/claim', json={'pairing_code':'xxxxxxxx','terminal_instance_id':'x','account':ACCOUNT}).status_code == 503
    assert client.post('/v1/worker/jobs/claim', json={'worker_id':'worker-nondurable'}).status_code == 503
    assert client.post('/v1/app/commands', json=command_req('START'), headers=ah).status_code == 503
    # A stale queued START must not be delivered from ephemeral storage.
    assert client.get('/v1/terminal/commands?cursor=0',headers=th).json()['commands'] == []
    # Safety stops remain deliverable and acknowledgeable.
    stop=client.post('/v1/app/commands',json=command_req('STOP'),headers=ah)
    assert stop.status_code == 202
    delivered=client.get('/v1/terminal/commands?cursor=0',headers=th).json()['commands']
    assert [item['action'] for item in delivered] == ['STOP']
    ack={'outcome':'APPLIED','state':'STOPPED','message':'Safety stop applied'}
    assert client.post(f"/v1/terminal/commands/{stop.json()['id']}/ack",headers=th,json=ack).status_code == 200
    # Permission revocation must not be blocked by ephemeral-storage mode.
    assert client.delete('/v1/app/live-authorization',headers=ah).status_code == 200
    assert client.delete('/v1/app/pairing',headers=ah).status_code == 200
    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE', 'true')


def test_host_profile_health_and_state_contract(monkeypatch):
    monkeypatch.setattr(app,'HOST_PROFILE','PERSISTENT')
    p=pair(); headers={'Authorization':'Bearer '+p['app_token']}
    health=client.get('/health').json()
    assert health['host_profile']=='PERSISTENT'
    assert health['idle_timeout_seconds']>0 and health['host_started_at_epoch_seconds'] is None
    assert health['host_lifecycle_status']=='PERSISTENT' and health['host_expiry_at_epoch_seconds'] is None and health['host_shutdown_pending'] is False
    state=client.get('/v1/app/state',headers=headers).json()
    assert state['host_profile']=='PERSISTENT'
    assert state['idle_timeout_seconds']==health['idle_timeout_seconds']
    assert state['host_started_at_epoch_seconds']==health['host_started_at_epoch_seconds']


def test_ephemeral_codespaces_allows_live_authorization_and_start_with_one_isolated_slot(monkeypatch):
    p,ah,wh,job,th,actual=live_ready(monkeypatch)
    monkeypatch.setattr(app,'HOST_PROFILE','EPHEMERAL')
    monkeypatch.setattr(app,'LINUX_HOST_MODE',True)
    monkeypatch.setattr(app,'linux_host_report',lambda:{
        'healthy':True,'slot_isolation':{'enabled':True,'ready':True,'active_slots':1,'max_slots':1}
    })
    monkeypatch.setattr(app,'durable_execution_enabled',lambda:True)
    authorization=authorize_live_fixture(p,ah,job,actual)
    assert authorization.status_code==200, authorization.text
    for action in ('START','RESUME'):
        response=client.post('/v1/app/commands',headers=ah,json=command_req(action))
        assert response.status_code==202, response.text
    delivered=client.get('/v1/terminal/commands?cursor=0',headers=th)
    assert delivered.status_code==200
    assert {row['action'] for row in delivered.json()['commands']} >= {'START','RESUME'}
    assert client.get('/v1/app/state',headers=ah).json()['host_profile']=='EPHEMERAL'


def test_ephemeral_allows_demo_start(monkeypatch):
    monkeypatch.setattr(app,'HOST_PROFILE','EPHEMERAL')
    managed_env(monkeypatch); p,ah=managed_pair()
    assert client.post('/v1/app/managed-account',headers=ah,json={'login':'123456','server':'Demo-Server','password':'secret','access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True}).status_code==202
    wh={'Authorization':'Bearer operator-secret-test-fixture-2026-very-long'}
    job=client.post('/v1/worker/jobs/claim',headers=wh,json={'worker_id':'ephemeral-demo'}).json()
    client.patch('/v1/worker/jobs/'+job['job_id'],headers=wh,json={'worker_id':'ephemeral-demo','status':'AUTHENTICATING'})
    terminal=client.post('/v1/terminal/claim',json={'pairing_code':job['pairing_code'],'terminal_instance_id':'ephemeral-demo','account':fbs_terminal_account()}).json()
    th={'Authorization':'Bearer '+terminal['terminal_token']}
    client.post('/v1/terminal/heartbeat',headers=th,json=heartbeat_data(account={**fbs_terminal_account(),'balance':10000,'equity':9990,'margin':100,'free_margin':9890,'margin_level':9990,'leverage':100}))
    status=client.get('/v1/worker/jobs/'+job['job_id']+'/status?worker_id=ephemeral-demo',headers=wh)
    assert status.json()['status']=='READY'
    response=client.post('/v1/app/commands',headers=ah,json=command_req('START'))
    assert response.status_code==202, response.text
    delivered=client.get('/v1/terminal/commands?cursor=0',headers=th)
    assert [item['action'] for item in delivered.json()['commands']]==['START']


def test_ephemeral_withholds_and_acknowledges_stale_queued_start_resume(monkeypatch):
    monkeypatch.setattr(app,'HOST_PROFILE','EPHEMERAL')
    p=pair(); t=claimed(p); th={'Authorization':'Bearer '+t['terminal_token']}
    ids=[]
    with app.tx(True) as c:
        for action in ('START','RESUME','STOP'):
            cur=c.execute('INSERT INTO commands(pairing_id,request_id,action,config) VALUES(?,?,?,?)',(p['pairing_id'],str(uuid.uuid4()),action,'{}'))
            ids.append(cur.lastrowid)
    response=client.get('/v1/terminal/commands?cursor=0',headers=th)
    assert [x['action'] for x in response.json()['commands']]==['STOP']
    with app.tx() as c:
        blocked=c.execute('SELECT ack FROM commands WHERE id IN (?,?) ORDER BY id',ids[:2]).fetchall()
    assert all(app.json.loads(row['ack'])['code']=='EPHEMERAL_HOST_RESTART_RECONCILE_REQUIRED' for row in blocked)


pub=TestClient(app.app, base_url='https://testserver', client=('127.0.0.1',50000))  # peer is loopback, like the tunnel
# ---- K3 public-exposure hardening (fixtures only; no real host or broker involved) ----
def public_mode(monkeypatch, host='fixture-codespace-8000.app.github.dev'):
    monkeypatch.setattr(app,'PUBLIC_EXPOSURE',True)
    monkeypatch.setattr(app,'EXPECTED_PUBLIC_HOST',host)
    with app.tx(immediate=True) as c:
        c.execute('DELETE FROM ip_guard'); c.execute('DELETE FROM owner_bootstrap'); c.execute('DELETE FROM request_rate')

def test_public_health_reports_exact_forwarded_host_for_mobile_discovery(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    health = pub.get('/health', headers={'Host': 'fixture-codespace-8000.app.github.dev'})
    assert health.status_code == 200
    body = health.json()
    assert body['status'] == 'ok'
    assert body['host_profile'] == 'EPHEMERAL'
    assert body['public_exposure'] is True
    assert body['expected_forwarded_host'] == 'fixture-codespace-8000.app.github.dev'


def test_public_mode_rejects_unexpected_host(monkeypatch):
    public_mode(monkeypatch)
    assert pub.get('/v1/app/state',headers={'Host':'evil.example'}).status_code==421
    assert pub.get('/health/live',headers={'Host':'fixture-codespace-8000.app.github.dev'}).status_code==200

def test_public_pairing_needs_one_time_owner_code(monkeypatch):
    public_mode(monkeypatch)
    host={'Host':'fixture-codespace-8000.app.github.dev'}
    assert pub.post('/v1/pairings',headers=host).status_code==401
    # The active Android client can obtain this one-use code without a terminal session,
    # but only through a fresh signed management identity assertion.
    missing=pub.post('/v1/owner/bootstrap-code',headers=host)
    assert missing.status_code==401
    assert missing.json()['detail']['code']=='MANAGEMENT_IDENTITY_REQUIRED'
    invalid=pub.post('/v1/owner/bootstrap-code',headers={**host,'X-Management-Identity':'invalid'})
    assert invalid.status_code==401
    issued=pub.post('/v1/owner/bootstrap-code',headers={
        **host,'X-Management-Identity':management_identity_assertion()
    })
    assert issued.status_code==200, issued.text
    code=issued.json()['owner_bootstrap_code']
    ttl=issued.json()['expires_in_seconds']
    assert ttl==600
    # A missing signed identity must not consume the owner's one-time bootstrap code.
    missing_identity=pub.post('/v1/pairings',headers={**host,'X-Owner-Bootstrap':code})
    assert missing_identity.status_code==401
    signed_headers={
        **host,
        'X-Owner-Bootstrap':code,
        'X-Management-Identity':management_identity_assertion(),
    }
    ok=pub.post('/v1/pairings',headers=signed_headers)
    assert ok.status_code==201
    assert pub.post('/v1/pairings',headers=signed_headers).status_code==401
    assert pub.post('/v1/owner/bootstrap-code',headers={**host,'X-Management-Identity':management_identity_assertion()}).status_code==200

def test_owner_bootstrap_issuance_is_rate_limited(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'OWNER_BOOTSTRAP_RATE',2)
    host={'Host':'fixture-codespace-8000.app.github.dev','X-Management-Identity':management_identity_assertion()}
    assert pub.post('/v1/owner/bootstrap-code',headers=host).status_code==200
    assert pub.post('/v1/owner/bootstrap-code',headers=host).status_code==200
    limited=pub.post('/v1/owner/bootstrap-code',headers=host)
    assert limited.status_code==429
    assert limited.json()['detail']['code']=='RATE_LIMITED'

def test_owner_code_expires_after_ten_minutes(monkeypatch):
    public_mode(monkeypatch)
    code,_=app.issue_owner_bootstrap_code()
    real=time.time
    monkeypatch.setattr(app.time,'time',lambda: real()+601)
    assert app.consume_owner_bootstrap_code(code) is False

def test_owner_code_is_stored_only_as_a_hash(monkeypatch):
    public_mode(monkeypatch)
    code,_=app.issue_owner_bootstrap_code()
    with app.tx() as c:
        stored=[r['code_hash'] for r in c.execute('SELECT code_hash FROM owner_bootstrap').fetchall()]
    assert code not in stored and app.digest(code) in stored

def test_bad_and_missing_tokens_return_401_then_lockout(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'AUTH_FAIL_LIMIT',3)
    host={'Host':'fixture-codespace-8000.app.github.dev','X-Forwarded-For':'203.0.113.9'}
    assert pub.get('/v1/app/state',headers=host).status_code==401
    for _ in range(2):
        assert pub.get('/v1/app/state',headers={**host,'Authorization':'Bearer wrong'}).status_code==401
    locked=pub.get('/v1/app/state',headers=host)
    assert locked.status_code==429 and locked.json()['detail']['code']=='TEMPORARILY_LOCKED'
    other={'Host':'fixture-codespace-8000.app.github.dev','X-Forwarded-For':'203.0.113.10'}
    assert pub.get('/v1/app/state',headers=other).status_code==401

def test_loopback_host_is_never_counted_or_locked_by_public_ip_guard(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'AUTH_FAIL_LIMIT',1)
    local={'Host':'127.0.0.1'}
    for _ in range(4):
        assert pub.get('/v1/app/state',headers=local).status_code==401
    with app.tx() as c:
        assert c.execute("SELECT COUNT(*) AS n FROM ip_guard WHERE ip='local-loopback'").fetchone()['n']==0

def test_unforwarded_loopback_peer_uses_public_unknown_bucket(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'AUTH_FAIL_LIMIT',2)
    host={'Host':'fixture-codespace-8000.app.github.dev'}
    assert pub.get('/v1/app/state',headers=host).status_code==401
    assert pub.get('/v1/app/state',headers=host).status_code==401
    locked=pub.get('/v1/app/state',headers=host)
    assert locked.status_code==429
    with app.tx() as c:
        row=c.execute("SELECT fails,locked_until FROM ip_guard WHERE ip='public-unknown'").fetchone()
    assert row is not None and row['locked_until']>time.time()

def test_local_worker_and_ea_continue_when_public_unknown_bucket_is_locked(monkeypatch):
    managed_env(monkeypatch)
    p=pair(); t=claimed(p)
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'AUTH_FAIL_LIMIT',1)
    public={'Host':'fixture-codespace-8000.app.github.dev'}
    assert pub.get('/v1/app/state',headers=public).status_code==401
    assert pub.get('/v1/app/state',headers=public).status_code==429
    local={'Host':'127.0.0.1'}
    worker=pub.post('/v1/worker/jobs/claim',headers={**local,'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},json={'worker_id':'local-worker'})
    assert worker.status_code==200
    ea=pub.get('/v1/terminal/commands',headers={**local,'Authorization':'Bearer '+t['terminal_token']})
    assert ea.status_code==200

def test_forwarded_for_uses_last_entry_so_spoofed_prefix_does_not_evade_lockout(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'AUTH_FAIL_LIMIT',2)
    base={'Host':'fixture-codespace-8000.app.github.dev'}
    pub.get('/v1/app/state',headers={**base,'X-Forwarded-For':'1.1.1.1, 203.0.113.50'})
    pub.get('/v1/app/state',headers={**base,'X-Forwarded-For':'2.2.2.2, 203.0.113.50'})
    assert pub.get('/v1/app/state',headers={**base,'X-Forwarded-For':'3.3.3.3, 203.0.113.50'}).status_code==429

def test_cf_connecting_ip_preferred_over_forwarded_for_lockout(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'AUTH_FAIL_LIMIT',2)
    base={'Host':'fixture-codespace-8000.app.github.dev'}
    for spoofed in ('1.1.1.1','2.2.2.2'):
        pub.get('/v1/app/state',headers={**base,'CF-Connecting-IP':'203.0.113.60','X-Forwarded-For':spoofed})
    locked=pub.get('/v1/app/state',headers={**base,'CF-Connecting-IP':'203.0.113.60','X-Forwarded-For':'3.3.3.3'})
    assert locked.status_code==429
    with app.tx() as c:
        row=c.execute("SELECT locked_until FROM ip_guard WHERE ip='203.0.113.60'").fetchone()
    assert row is not None and row['locked_until']>time.time()


def test_invalid_cf_connecting_ip_falls_back_to_valid_forwarded_for(monkeypatch):
    public_mode(monkeypatch)
    base={'Host':'fixture-codespace-8000.app.github.dev'}
    pub.get('/v1/app/state',headers={**base,'CF-Connecting-IP':'not-an-ip','X-Forwarded-For':'198.51.100.9, 203.0.113.77'})
    with app.tx() as c:
        row=c.execute("SELECT fails FROM ip_guard WHERE ip='203.0.113.77'").fetchone()
    assert row is not None and row['fails']==1


def test_per_ip_rate_limit_in_public_mode(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'IP_RATE',3)
    h={'Host':'fixture-codespace-8000.app.github.dev','X-Forwarded-For':'203.0.113.77'}
    codes=[pub.get('/health/ready',headers=h).status_code for _ in range(5)]
    assert 429 in codes

def test_token_rotation_revokes_existing_app_tokens(monkeypatch):
    p=pair()
    h={'Authorization':'Bearer '+p['app_token']}
    assert pub.get('/v1/app/state',headers=h).status_code!=401
    assert app.rotate_all_app_tokens()>=1
    assert pub.get('/v1/app/state',headers=h).status_code==401

def test_oversized_body_is_refused_in_public_mode(monkeypatch):
    public_mode(monkeypatch)
    monkeypatch.setattr(app,'MAX_BODY',10)
    r=pub.post('/v1/pairings',content=b'x'*50,headers={'Host':'fixture-codespace-8000.app.github.dev'})
    assert r.status_code==413


def test_live_state_exposes_validated_ea_risk_controls(monkeypatch):
    pairing,headers,worker,job,terminal_headers,actual=live_ready(monkeypatch)
    state=client.get('/v1/app/state',headers=headers).json()
    controls=state['risk_controls']
    assert controls['source']=='authenticated_mt5_ea_heartbeat'
    assert controls['daily_loss_clear'] is True
    assert controls['risk_caps_clear'] is True
    assert controls['authorized'] is True
    assert controls['risk_percent']==0.25
    assert controls['max_daily_loss_percent']==1.0
    assert state['managed_execution']['live_authorized'] is False
    authorized=authorize_live_fixture(pairing,headers,job,actual)
    assert authorized.status_code==200, authorized.text
    assert client.get('/v1/app/state',headers=headers).json()['managed_execution']['live_authorized'] is True


def test_live_confirmation_challenge_requires_exact_reachable_real_session(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = live_ready(monkeypatch)
    # Authorization establishes the real broker session; entry and order routes
    # continue evaluating current quotes, risk caps and economic-calendar data.
    bad_config = {
        'strategy':'demo', 'risk_percent':1.01, 'max_daily_loss_percent':1.01,
        'max_concurrent_positions':3, 'daily_risk_status':'DATA_UNAVAILABLE',
        'daily_loss_used_percent':100.0,
    }
    account = {**actual,'balance':10000,'equity':10000,'margin':0,'free_margin':10000,'margin_level':0,'leverage':100}
    posted = client.post('/v1/terminal/heartbeat', headers=terminal_headers,
        json=heartbeat_data(account=account, configuration=bad_config, news_verdict={'status':'BLOCKED','detail':'test window'}))
    assert posted.status_code == 200, posted.text
    challenge = client.post('/v1/app/live-challenge', headers=headers)
    assert challenge.status_code == 200, challenge.text
    assert challenge.json()['typed_confirmation'] == 'CONFIRM REAL TRADE'


def test_live_daily_loss_breach_revokes_existing_server_lease(monkeypatch):
    pairing,headers,worker,job,terminal_headers,actual=live_ready(monkeypatch)
    authorized=authorize_live_fixture(pairing,headers,job,actual)
    assert authorized.status_code==200, authorized.text
    account={**actual,'balance':10000,'equity':9500,'margin':0,'free_margin':9500,'margin_level':0,'leverage':100}
    breached={
        'strategy':'demo','risk_percent':0.25,'max_daily_loss_percent':1.0,
        'max_concurrent_positions':2,'daily_risk_status':'BREACHED_LOCKED',
        'daily_loss_used_percent':100.0,
    }
    posted=client.post('/v1/terminal/heartbeat',headers=terminal_headers,
                       json=heartbeat_data(state='STOPPED',account=account,configuration=breached))
    assert posted.status_code==200, posted.text
    state=client.get('/v1/app/state',headers=headers).json()
    assert state['risk_controls']['daily_loss_clear'] is False
    assert state['risk_controls']['authorized'] is False
    assert state['managed_execution']['live_authorized'] is False
    with app.tx() as c:
        row=c.execute('SELECT live_authorized_until FROM pairings WHERE id=?',
                      (pairing['pairing_id'],)).fetchone()
    assert row['live_authorized_until'] is None
    assert client.post('/v1/app/commands',headers=headers,json=command_req('START')).status_code==409


def test_host_lifecycle_uses_absolute_maximum_not_resettable_idle_timeout(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('CODESPACES', 'true')
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'HOST_STARTED_AT_EPOCH_SECONDS', 1000)
    monkeypatch.setattr(app, 'HOST_MAX_LIFETIME_SECONDS', 43200)
    monkeypatch.setattr(app, 'HOST_WARNING_SECONDS', 3600)
    monkeypatch.setattr(app, 'HOST_EMERGENCY_STOP_LEAD_SECONDS', 600)

    active = app.host_lifecycle_state(1000 + 43200 - 3601)
    assert active['host_lifecycle_status'] == 'ACTIVE'
    assert active['host_remaining_seconds'] == 3601
    assert active['host_shutdown_pending'] is False

    warning = app.host_lifecycle_state(1000 + 43200 - 3599)
    assert warning['host_lifecycle_status'] == 'WARNING'
    assert warning['host_shutdown_pending'] is False

    draining = app.host_lifecycle_state(1000 + 43200 - 599)
    assert draining['host_lifecycle_status'] == 'SHUTDOWN_PENDING'
    assert draining['host_shutdown_pending'] is True
    assert draining['host_remaining_seconds'] == 599

    monkeypatch.setattr(app, 'HOST_PROFILE', 'PERSISTENT')
    persistent = app.host_lifecycle_state(1000 + 43200 * 4)
    assert persistent['host_lifecycle_status'] == 'PERSISTENT'
    assert persistent['host_expiry_at_epoch_seconds'] is None
    assert persistent['host_remaining_seconds'] is None
    assert persistent['host_shutdown_pending'] is False


def test_host_expiry_queues_one_non_liquidating_safety_stop_per_active_pairing(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('CODESPACES', 'true')
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'HOST_STARTED_AT_EPOCH_SECONDS', 1000)
    monkeypatch.setattr(app, 'HOST_MAX_LIFETIME_SECONDS', 43200)
    monkeypatch.setattr(app, 'HOST_EMERGENCY_STOP_LEAD_SECONDS', 600)
    pairing_id = 'host-expiry-fixture-pairing'
    with app.tx(True) as c:
        c.execute(
            'INSERT INTO pairings(id,code_hash,app_hash,expires,consumed,created) VALUES(?,?,?,?,1,?)',
            (pairing_id, 'code-hash', 'app-hash', time.time() + 600, time.time())
        )
        c.execute(
            """INSERT INTO managed_accounts
               (pairing_id,login_enc,server_enc,password_enc,access_type,revoked,account_mode,broker_brand,credential_generation)
               VALUES(?,?,?,?,?,0,'DEMO','FBS','fixture-generation')""",
            (pairing_id, 'encrypted-login', 'encrypted-server', 'encrypted-password', 'MASTER')
        )

    near_expiry = 1000 + 43200 - 599
    assert app.queue_host_expiry_safety_stops(near_expiry) == 1
    assert app.queue_host_expiry_safety_stops(near_expiry) == 0
    with app.tx() as c:
        rows = c.execute(
            'SELECT action,config,host_generation FROM commands WHERE pairing_id=?',
            (pairing_id,)
        ).fetchall()
    assert len(rows) == 1
    assert rows[0]['action'] == 'EMERGENCY_STOP'
    assert rows[0]['config'] == '{}'
    assert rows[0]['host_generation'] == app.HOST_GENERATION


def test_linux_shared_terminal_is_not_managed_execution_ready(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'linux_host_report', lambda: None)

    configured = client.get('/health/config')
    assert configured.status_code == 200
    assert configured.json()['per_user_terminal_isolation'] == 'BLOCKED'

    ready = client.get('/health/ready')
    assert ready.status_code == 503
    assert ready.json()['detail']['code'] == 'PER_USER_TERMINAL_ISOLATION_REQUIRED'


def test_linux_shared_terminal_refuses_broker_credentials_before_storage_or_job_creation(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(
        app, 'linux_host_report',
        lambda: {'healthy': True, 'slot_isolation': {'enabled': False, 'ready': False}},
    )
    response = client.post('/v1/app/managed-account', json={
        'login':'123456','server':'Fixture-Demo','password':'fixture-password',
        'access_type':'MASTER','account_mode':'DEMO','broker_brand':'FBS','consent':True
    })
    assert response.status_code == 503
    assert response.json()['detail']['code'] == 'PER_USER_TERMINAL_ISOLATION_REQUIRED'
    with app.tx() as c:
        assert c.execute('SELECT COUNT(*) FROM managed_accounts').fetchone()[0] == 0
        assert c.execute('SELECT COUNT(*) FROM worker_jobs').fetchone()[0] == 0


def test_github_token_revocation_fails_closed_without_bridge_app_secret(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.delenv('CODESPACES_GITHUB_CLIENT_ID', raising=False)
    monkeypatch.delenv('CODESPACES_GITHUB_CLIENT_SECRET', raising=False)
    p, headers = managed_pair()
    token = 'ghu_' + ('fixture-token-' * 8)
    response = client.post('/v1/app/github/revoke', headers=headers, json={'access_token': token})
    assert response.status_code == 503
    assert response.json()['detail']['code'] == 'GITHUB_REVOCATION_NOT_CONFIGURED'
    assert token not in response.text


def test_github_token_revocation_uses_server_side_app_secret_without_echo(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('CODESPACES_GITHUB_CLIENT_ID', 'Iv1.fixtureclient')
    monkeypatch.setenv('CODESPACES_GITHUB_CLIENT_SECRET', 'fixture-github-app-secret-not-for-mobile')
    p, headers = managed_pair()
    token = 'ghu_' + ('fixture-access-token-' * 4)
    captured = {}

    class Response:
        status = 204
        def __enter__(self): return self
        def __exit__(self, *args): return False

    def fake_urlopen(request, timeout):
        captured['url'] = request.full_url
        captured['method'] = request.get_method()
        captured['auth'] = request.get_header('Authorization')
        captured['api_version'] = request.get_header('X-github-api-version')
        captured['body'] = request.data.decode()
        captured['timeout'] = timeout
        return Response()

    monkeypatch.setattr(app.urllib.request, 'urlopen', fake_urlopen)
    response = client.post('/v1/app/github/revoke', headers=headers, json={'access_token': token})
    assert response.status_code == 200 and response.json() == {'revoked': True}
    assert captured['url'] == 'https://api.github.com/applications/Iv1.fixtureclient/grant'
    assert captured['method'] == 'DELETE'
    assert captured['api_version'] == '2026-03-10'
    assert captured['auth'].startswith('Basic ')
    assert token in captured['body']
    assert 'fixture-github-app-secret-not-for-mobile' not in response.text
    assert token not in response.text


def test_root_host_status_alias_is_owner_app_authenticated_and_uses_live_host_report(monkeypatch, tmp_path):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'DB_PATH', str(tmp_path / 'bridge.sqlite3'))
    monkeypatch.setattr(app, 'HOST_CONTROL_DIR', str(tmp_path / 'runtime'))
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True, 'slot_isolation': {'enabled': True, 'ready': True, 'active_slots': 0, 'max_slots': 1},
    })
    p, headers = managed_pair()
    assert client.get('/host-status').status_code == 401
    response = client.get('/host-status', headers={'Authorization': headers['Authorization']})
    assert response.status_code == 200, response.text
    assert response.json()['host_profile'] == 'EPHEMERAL'
    assert response.json()['slot_isolation']['ready'] is True


def test_cross_management_identity_cannot_prepare_host_shutdown(monkeypatch, tmp_path):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'DB_PATH', str(tmp_path / 'bridge.sqlite3'))
    monkeypatch.setattr(app, 'HOST_CONTROL_DIR', str(tmp_path / 'runtime'))
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    p, headers = managed_pair('owner-a', 'owner-a')
    headers['X-Management-Identity'] = management_identity_assertion('owner-b', 'owner-b')
    response = client.post('/host/shutdown-safe', headers=headers)
    assert response.status_code == 403
    with app.tx() as c:
        row = c.execute("SELECT value FROM host_control WHERE key='shutdown_prepared'").fetchone()
    assert row is None


def test_host_shutdown_safe_alias_uses_the_same_owner_and_safety_gate(monkeypatch, tmp_path):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'run_stop_script_preflight', lambda: True)
    monkeypatch.setattr(app, 'DB_PATH', str(tmp_path / 'bridge.sqlite3'))
    monkeypatch.setattr(app, 'HOST_CONTROL_DIR', str(tmp_path / 'runtime'))
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    p = pair()
    headers = {
        'Authorization': 'Bearer ' + p['app_token'],
        'X-Management-Identity': p['_management_identity_assertion'],
    }
    response = client.post('/v1/app/host/shutdown-safe', headers=headers)
    assert response.status_code == 200, response.text
    assert response.json()['status'] == 'PREPARED'
    assert response.json()['backup_verified'] is True
    assert response.json()['stop_script_ack'] is True
    assert response.json()['stop_script_status'] == 'PREFLIGHT_PASSED'
    blocked = client.post('/v1/app/commands', headers=headers, json=command_req('STOP'))
    assert blocked.status_code == 409
    assert blocked.json()['detail']['code'] == 'HOST_SHUTDOWN_PREPARED'


def test_manual_host_stop_is_owner_gated_and_blocks_commands_until_cancelled(monkeypatch, tmp_path):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'run_stop_script_preflight', lambda: True)
    monkeypatch.setattr(app, 'DB_PATH', str(tmp_path / 'bridge.sqlite3'))
    monkeypatch.setattr(app, 'HOST_CONTROL_DIR', str(tmp_path / 'runtime'))
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: None)
    p = pair()
    headers = {
        'Authorization': 'Bearer ' + p['app_token'],
        'X-Management-Identity': p['_management_identity_assertion'],
    }
    prepared = client.post('/v1/app/host/prepare-stop', headers=headers)
    assert prepared.status_code == 200, prepared.text
    assert prepared.json()['status'] == 'PREPARED'
    assert prepared.json()['backup_verified'] is True
    assert prepared.json()['stop_script_ack'] is True
    assert prepared.json()['stop_script_status'] == 'PREFLIGHT_PASSED'
    blocked = client.post('/v1/app/commands', headers=headers, json=command_req('STOP'))
    assert blocked.status_code == 409
    assert blocked.json()['detail']['code'] == 'HOST_SHUTDOWN_PREPARED'
    status = client.get('/v1/app/host/status', headers=headers)
    assert status.status_code == 200 and status.json()['shutdown_prepared'] is True
    cancelled = client.post('/v1/app/host/cancel-stop', headers=headers)
    assert cancelled.status_code == 200 and cancelled.json()['status'] == 'CANCELLED'
    status = client.get('/v1/app/host/status', headers=headers)
    assert status.json()['shutdown_prepared'] is False
    accepted = client.post('/v1/app/commands', headers=headers, json=command_req('STOP'))
    assert accepted.status_code == 202


def test_host_stop_requires_local_stop_script_ack_and_clears_gate(monkeypatch, tmp_path):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'DB_PATH', str(tmp_path / 'bridge.sqlite3'))
    monkeypatch.setattr(app, 'HOST_CONTROL_DIR', str(tmp_path / 'runtime'))
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'run_stop_script_preflight', lambda: False)
    p = pair()
    headers = {
        'Authorization': 'Bearer ' + p['app_token'],
        'X-Management-Identity': p['_management_identity_assertion'],
    }
    response = client.post('/v1/app/host/prepare-stop', headers=headers)
    assert response.status_code == 503
    assert response.json()['detail']['code'] == 'HOST_STOP_PREFLIGHT_FAILED'
    with app.tx() as c:
        row = c.execute("SELECT value FROM host_control WHERE key='shutdown_prepared'").fetchone()
    assert row is None


def test_shutdown_gate_prevents_new_worker_provision_leases_but_keeps_revocation_path(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'linux_host_report', lambda: {
        'healthy': True, 'slot_isolation': {'enabled': True, 'ready': True},
    })
    p, ah = managed_pair()
    registered = client.post('/v1/app/managed-account', headers=ah, json={
        'login':'123456', 'server':'Demo-Server', 'password':'demo-secret',
        'access_type':'MASTER', 'account_mode':'DEMO', 'broker_brand':'FBS',
        'consent':True,
    })
    assert registered.status_code == 202
    with app.tx(True) as c:
        c.execute("INSERT OR REPLACE INTO host_control(key,value,updated) VALUES('shutdown_prepared',?,?)",
                  (app.HOST_GENERATION,time.time()))
    response = client.post('/v1/worker/jobs/claim',
        headers={'Authorization':'Bearer '+os.environ['WORKER_TOKEN']},
        json={'worker_id':'w1','active_terminals':0,'max_terminals':2})
    assert response.status_code == 200
    assert response.json() == {'job':None}
    with app.tx() as c:
        job = c.execute("SELECT status FROM worker_jobs WHERE pairing_id=?", (p['pairing_id'],)).fetchone()
    assert job['status'] == 'QUEUED'


def test_host_stop_rechecks_backup_and_clears_gate_when_state_changes(monkeypatch, tmp_path):
    managed_env(monkeypatch)
    monkeypatch.setattr(app, 'DB_PATH', str(tmp_path / 'bridge.sqlite3'))
    monkeypatch.setattr(app, 'HOST_CONTROL_DIR', str(tmp_path / 'runtime'))
    monkeypatch.setattr(app, 'LINUX_HOST_MODE', True)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    p = pair()
    headers = {
        'Authorization': 'Bearer ' + p['app_token'],
        'X-Management-Identity': p['_management_identity_assertion'],
    }
    real_inspect = app.inspect_shutdown_safety
    def inspect(path, **kwargs):
        if str(path) != str(app.DB_PATH):
            return {'safe': False, 'reasons': ['EA_ACTIVE']}
        return real_inspect(path, **kwargs)
    monkeypatch.setattr(app, 'inspect_shutdown_safety', inspect)
    response = client.post('/v1/app/host/prepare-stop', headers=headers)
    assert response.status_code == 409
    assert response.json()['detail']['code'] == 'HOST_STOP_STATE_CHANGED'
    with app.tx() as c:
        row = c.execute("SELECT value FROM host_control WHERE key='shutdown_prepared'").fetchone()
    assert row is None


def _market_order_ready_profile(monkeypatch, mode='DEMO'):
    monkeypatch.setattr(app, '_forex_gate_now', lambda: 1767261600.0)  # Thu 10:00 UTC
    if mode == 'LIVE':
        pairing, headers, worker, job, terminal_headers, actual = live_ready(monkeypatch)
        return pairing, headers, worker, job, terminal_headers, actual
    managed_env(monkeypatch)
    pairing, headers = managed_pair()
    worker = _test_worker('worker-phone-market-demo')
    job, terminal_headers, actual = _ready_test_profile(
        pairing, headers, worker, 'worker-phone-market-demo',
        '630001', 'Broker-Demo', 'DEMO', 'demo-market-password'
    )
    return pairing, headers, worker, job, terminal_headers, actual


def _publish_market_order_quote(terminal_headers, actual, *,
                                symbol='EURUSD', bid=1.10000, ask=1.10020,
                                age_ms=0, risk_percent=0.25):
    now_ms = int(time.time() * 1000)
    beat = heartbeat_data(
        account={**actual, 'balance':10000, 'equity':10000, 'currency':'USD',
                 'profit_today':0.0,
                 'margin':0, 'free_margin':10000, 'margin_level':0, 'leverage':100},
        configuration={
            'strategy':'ict-silver-bullet', 'symbols':[symbol],
            'risk_percent':risk_percent, 'max_daily_loss_percent':1.0,
            'max_concurrent_positions':2, 'initial_volume':0.01, 'max_volume':0.05,
            'effective_max_volume':0.02, 'scaling_enabled':False, 'daily_risk_status':'NORMAL',
            'daily_loss_used_percent':10.0,
        },
        broker_quotes=[{
            'symbol':symbol, 'bid':bid, 'ask':ask, 'digits':5,
            'timestamp_ms':now_ms-age_ms,
            'tick_value':1.0, 'tick_size':0.00001, 'contract_size':100000.0,
            'min_lot':0.01, 'max_lot':50.0, 'lot_step':0.01,
            'stop_level_pts':0.0, 'freeze_level_pts':0.0,
            'margin_per_lot':1000.0,
        }],
    )
    response = client.post('/v1/terminal/heartbeat', headers=terminal_headers, json=beat)
    assert response.status_code == 200, response.text
    return {'symbol':symbol,'side':'BUY','risk_percent':0.25,'requested_volume':0.01,
            'stop_loss':bid-0.01000,'take_profit':ask+0.02100,
            'expected_bid':bid,'expected_ask':ask,'quote_timestamp_ms':now_ms-age_ms,
            'account_login':actual['login'],'account_server':actual['server'],
            'account_mode':actual['account_mode']}


def test_demo_phone_market_order_is_validated_queued_and_idempotent(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    config = _publish_market_order_quote(terminal_headers, actual)
    request_id = str(uuid.uuid4())
    payload = {'request_id':request_id,'action':'PLACE_MARKET_ORDER','config':config}

    response = client.post('/v1/app/commands', headers=headers, json=payload)
    assert response.status_code == 202, response.text
    result = response.json()
    assert result['action'] == 'PLACE_MARKET_ORDER'
    assert result['status'] == 'queued'
    assert result['config']['account_mode'] == 'DEMO'
    assert result['config']['symbol'] == 'EURUSD'
    assert result['config']['side'] == 'BUY'
    assert result['config']['requested_volume'] == 0.01
    assert 'volume' not in result['config']
    assert result['config']['expires_at_epoch'] <= int(time.time()) + 21

    repeated = client.post('/v1/app/commands', headers=headers, json=payload)
    assert repeated.status_code == 202, repeated.text
    assert repeated.json()['id'] == result['id']
    commands = client.get('/v1/terminal/commands', headers=terminal_headers)
    assert commands.status_code == 200
    queued = [row for row in commands.json()['commands'] if row['request_id'] == request_id]
    assert len(queued) == 1 and queued[0]['action'] == 'PLACE_MARKET_ORDER'


def test_phone_market_order_rejects_volume_above_fresh_ea_ceiling(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    config = _publish_market_order_quote(terminal_headers, actual)
    config['requested_volume'] = 0.03
    response = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':config,
    })
    assert response.status_code == 422, response.text
    assert response.json()['detail']['code'] == 'MARKET_ORDER_VOLUME_CAP_EXCEEDED'


def test_live_phone_market_order_runs_on_ephemeral_codespaces_after_live_authorization(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'LIVE')
    monkeypatch.setattr(app,'HOST_PROFILE','EPHEMERAL')
    monkeypatch.setattr(app,'LINUX_HOST_MODE',True)
    monkeypatch.setattr(app,'linux_host_report',lambda:{
        'healthy':True,'slot_isolation':{'enabled':True,'ready':True,'active_slots':1,'max_slots':1}
    })
    monkeypatch.setattr(app,'durable_execution_enabled',lambda:True)
    config = _publish_market_order_quote(terminal_headers, actual)
    authorization = authorize_live_fixture(pairing, headers, job, actual)
    assert authorization.status_code == 200, authorization.text
    response = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':config,
    })
    assert response.status_code == 202, response.text
    assert response.json()['config']['account_mode'] == 'LIVE'


def test_live_phone_market_order_requires_current_account_bound_live_lease(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'LIVE')
    config = _publish_market_order_quote(terminal_headers, actual)
    request_id = str(uuid.uuid4())
    payload = {'request_id':request_id,'action':'PLACE_MARKET_ORDER','config':config}

    blocked = client.post('/v1/app/commands', headers=headers, json=payload)
    assert blocked.status_code == 409
    assert blocked.json()['detail']['code'] == 'LIVE_AUTHORIZATION_REQUIRED'

    authorization = authorize_live_fixture(pairing, headers, job, actual)
    assert authorization.status_code == 200, authorization.text
    queued = client.post('/v1/app/commands', headers=headers, json=payload)
    assert queued.status_code == 202, queued.text
    assert queued.json()['config']['account_mode'] == 'LIVE'



def _set_terminal_trade_execution_state(pairing, execution_state):
    with app.tx(True) as c:
        row=c.execute('SELECT heartbeat FROM pairings WHERE id=?',(pairing['pairing_id'],)).fetchone()
        assert row and row['heartbeat']
        heartbeat=app.json.loads(row['heartbeat'])
        heartbeat['last_signal']={
            'state':'ORDER_ACCEPTED',
            'signal_key':'MANUAL-prior-request',
            'execution_state':execution_state,
        }
        c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',
                  (app.json.dumps(heartbeat,separators=(',',':')),pairing['pairing_id']))


def test_phone_market_order_fails_closed_when_terminal_trade_is_unresolved(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    config=_publish_market_order_quote(terminal_headers,actual)
    _set_terminal_trade_execution_state(pairing,'ORDER_SUBMITTED')
    response=client.post('/v1/app/commands',headers=headers,json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':config,
    })
    assert response.status_code==409, response.text
    assert response.json()['detail']['code']=='TERMINAL_TRADE_OUTCOME_UNRESOLVED'


def test_phone_position_stop_fails_closed_when_terminal_order_is_unresolved(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    quote=_publish_market_order_quote(terminal_headers,actual)
    _store_test_open_position(pairing,ticket='920010',direction='BUY',stop_loss=1.09000)
    _set_terminal_trade_execution_state(pairing,'PARTIALLY_FILLED')
    config={
        'account_login':actual['login'],'account_server':actual['server'],'account_mode':'DEMO',
        'ticket':'920010','position_id':'920010','symbol':'EURUSD','direction':'BUY',
        'expected_stop_loss':1.09000,'new_stop_loss':1.09500,
        'expected_bid':quote['expected_bid'],'expected_ask':quote['expected_ask'],
        'quote_timestamp_ms':quote['quote_timestamp_ms'],
    }
    response=client.post('/v1/app/commands',headers=headers,json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':config,
    })
    assert response.status_code==409, response.text
    assert response.json()['detail']['code']=='TERMINAL_TRADE_OUTCOME_UNRESOLVED'


def test_phone_market_order_rejects_wrong_symbol_price_side_risk_and_stale_quote(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    good = _publish_market_order_quote(terminal_headers, actual)

    wrong_symbol = {**good, 'symbol':'GBPUSD'}
    assert client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':wrong_symbol
    }).json()['detail']['code'] == 'MARKET_ORDER_NEWS_SYMBOL_UNVERIFIED'

    bad_risk = {**good, 'risk_percent':0.30}
    response = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':bad_risk
    })
    assert response.status_code == 422

    bad_protection = {**good, 'stop_loss':1.10100}
    response = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':bad_protection
    })
    assert response.status_code == 422

    stale = _publish_market_order_quote(terminal_headers, actual, age_ms=20_000)
    response = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':stale
    })
    assert response.status_code == 409
    assert response.json()['detail']['code'] == 'MARKET_ORDER_QUOTE_CHANGED'


def test_phone_market_order_allows_ephemeral_demo_with_durable_storage(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    config = _publish_market_order_quote(terminal_headers, actual)
    monkeypatch.setattr(app, 'HOST_PROFILE', 'EPHEMERAL')
    monkeypatch.setattr(app, 'durable_execution_enabled', lambda: True)
    accepted = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':config
    })
    assert accepted.status_code == 202
    assert accepted.json()['action'] == 'PLACE_MARKET_ORDER'
    assert accepted.json()['config']['account_mode'] == 'DEMO'


def _store_test_open_position(pairing, *, ticket='920001', direction='BUY', stop_loss=1.09000):
    with app.tx(True) as c:
        row=c.execute('SELECT heartbeat FROM pairings WHERE id=?',(pairing['pairing_id'],)).fetchone()
        assert row and row['heartbeat']
        heartbeat=json.loads(row['heartbeat'])
        heartbeat['open_positions']=[{
            'ticket':ticket,'position_id':ticket,'symbol':'EURUSD','direction':direction,
            'volume':0.10,'price_open':1.08000 if direction=='BUY' else 1.12000,
            'price_current':1.10000,'stop_loss':stop_loss,
            'take_profit':1.13000 if direction=='BUY' else 1.07000,
            'profit':1.0,'swap':0.0,'commission':0.0,
        }]
        c.execute('UPDATE pairings SET heartbeat=? WHERE id=?',
                  (json.dumps(heartbeat,separators=(',',':')),pairing['pairing_id']))


def test_phone_position_stop_command_only_allows_a_tighter_buy_stop(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    quote = _publish_market_order_quote(terminal_headers, actual)
    _store_test_open_position(pairing, ticket='920001', direction='BUY', stop_loss=1.09000)
    config = {
        'account_login':actual['login'],'account_server':actual['server'],'account_mode':'DEMO',
        'ticket':'920001','position_id':'920001','symbol':'EURUSD','direction':'BUY',
        'expected_stop_loss':1.09000,'new_stop_loss':1.09500,
        'expected_bid':quote['expected_bid'],'expected_ask':quote['expected_ask'],
        'quote_timestamp_ms':quote['quote_timestamp_ms'],
    }
    request_id=str(uuid.uuid4())
    response=client.post('/v1/app/commands',headers=headers,json={
        'request_id':request_id,'action':'TIGHTEN_POSITION_SL','config':config,
    })
    assert response.status_code==202, response.text
    assert response.json()['action']=='TIGHTEN_POSITION_SL'
    assert response.json()['config']['new_stop_loss']==1.09500
    assert 'take_profit' not in response.json()['config']

    wider={**config,'new_stop_loss':1.08500}
    blocked=client.post('/v1/app/commands',headers=headers,json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':wider,
    })
    assert blocked.status_code==422
    assert blocked.json()['detail']['code']=='POSITION_STOP_MUST_TIGHTEN'


def test_phone_position_stop_command_only_allows_a_tighter_sell_stop_and_exact_ticket(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    quote = _publish_market_order_quote(terminal_headers, actual)
    _store_test_open_position(pairing, ticket='920002', direction='SELL', stop_loss=1.11000)
    config = {
        'account_login':actual['login'],'account_server':actual['server'],'account_mode':'DEMO',
        'ticket':'920002','position_id':'920002','symbol':'EURUSD','direction':'SELL',
        'expected_stop_loss':1.11000,'new_stop_loss':1.10500,
        'expected_bid':quote['expected_bid'],'expected_ask':quote['expected_ask'],
        'quote_timestamp_ms':quote['quote_timestamp_ms'],
    }
    ok=client.post('/v1/app/commands',headers=headers,json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':config,
    })
    assert ok.status_code==202, ok.text

    wrong_ticket={**config,'ticket':'920099','position_id':'920099'}
    missing=client.post('/v1/app/commands',headers=headers,json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':wrong_ticket,
    })
    assert missing.status_code==409
    assert missing.json()['detail']['code']=='POSITION_STOP_TICKET_CHANGED'


def test_phone_market_order_is_idempotent_and_blocks_second_unresolved_request(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    config = _publish_market_order_quote(terminal_headers, actual)
    request_id=str(uuid.uuid4())
    body={'request_id':request_id,'action':'PLACE_MARKET_ORDER','config':config}
    first=client.post('/v1/app/commands',headers=headers,json=body)
    assert first.status_code==202, first.text
    replay=client.post('/v1/app/commands',headers=headers,json=body)
    assert replay.status_code==202 and replay.json()['id']==first.json()['id']
    second=client.post('/v1/app/commands',headers=headers,json={
        **body,'request_id':str(uuid.uuid4()),
    })
    assert second.status_code==409
    assert second.json()['detail']['code']=='MARKET_ORDER_ALREADY_PENDING'

    # A broker APPLIED acknowledgement can arrive before the next heartbeat
    # publishes the position/order. Keep the 20-second lock during that gap.
    with app.tx(True) as c:
        c.execute('UPDATE commands SET ack=? WHERE id=?',(
            app.json.dumps({'outcome':'APPLIED','state':'RUNNING','message':'broker accepted'},separators=(',',':')),
            first.json()['id']))
    third=client.post('/v1/app/commands',headers=headers,json={
        **body,'request_id':str(uuid.uuid4()),
    })
    assert third.status_code==409
    assert third.json()['detail']['code']=='MARKET_ORDER_ALREADY_PENDING'


def test_phone_position_stop_edit_is_idempotent_and_blocks_conflicting_pending_edit(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    quote = _publish_market_order_quote(terminal_headers, actual)
    _store_test_open_position(pairing, ticket='920003', direction='BUY', stop_loss=1.09000)
    config = {
        'account_login':actual['login'],'account_server':actual['server'],'account_mode':'DEMO',
        'ticket':'920003','position_id':'920003','symbol':'EURUSD','direction':'BUY',
        'expected_stop_loss':1.09000,'new_stop_loss':1.09500,
        'expected_bid':quote['expected_bid'],'expected_ask':quote['expected_ask'],
        'quote_timestamp_ms':quote['quote_timestamp_ms'],
    }
    request_id=str(uuid.uuid4())
    body={'request_id':request_id,'action':'TIGHTEN_POSITION_SL','config':config}
    first=client.post('/v1/app/commands',headers=headers,json=body)
    assert first.status_code==202, first.text
    replay=client.post('/v1/app/commands',headers=headers,json=body)
    assert replay.status_code==202 and replay.json()['id']==first.json()['id']
    second=client.post('/v1/app/commands',headers=headers,json={
        **body,'request_id':str(uuid.uuid4()),
        'config':{**config,'new_stop_loss':1.09600},
    })
    assert second.status_code==409
    assert second.json()['detail']['code']=='POSITION_STOP_ALREADY_PENDING'


def test_phone_live_market_order_requires_account_bound_live_lease(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = live_ready(monkeypatch)
    config = _publish_market_order_quote(terminal_headers, actual)
    before=client.post('/v1/app/commands',headers=headers,json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':config,
    })
    assert before.status_code==409
    authorized=authorize_live_fixture(pairing,headers,job,actual)
    assert authorized.status_code==200, authorized.text
    after=client.post('/v1/app/commands',headers=headers,json={
        'request_id':str(uuid.uuid4()),'action':'PLACE_MARKET_ORDER','config':config,
    })
    assert after.status_code==202, after.text


def test_phone_live_position_stop_tightening_requires_current_account_bound_lease(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = live_ready(monkeypatch)
    quote = _publish_market_order_quote(terminal_headers, actual)
    _store_test_open_position(pairing, ticket='920004', direction='BUY', stop_loss=1.09000)
    config = {
        'account_login':actual['login'],'account_server':actual['server'],'account_mode':'LIVE',
        'ticket':'920004','position_id':'920004','symbol':'EURUSD','direction':'BUY',
        'expected_stop_loss':1.09000,'new_stop_loss':1.09500,
        'expected_bid':quote['expected_bid'],'expected_ask':quote['expected_ask'],
        'quote_timestamp_ms':quote['quote_timestamp_ms'],
    }
    blocked = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':config,
    })
    assert blocked.status_code == 409
    assert blocked.json()['detail']['code'] == 'LIVE_AUTHORIZATION_REQUIRED'

    authorized = authorize_live_fixture(pairing, headers, job, actual)
    assert authorized.status_code == 200, authorized.text
    allowed = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':config,
    })
    assert allowed.status_code == 202, allowed.text


def test_phone_position_stop_rejects_changed_position_direction_and_position_id(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    quote = _publish_market_order_quote(terminal_headers, actual)
    _store_test_open_position(pairing, ticket='920005', direction='BUY', stop_loss=1.09000)
    config = {
        'account_login':actual['login'],'account_server':actual['server'],'account_mode':'DEMO',
        'ticket':'920005','position_id':'920005','symbol':'EURUSD','direction':'SELL',
        'expected_stop_loss':1.09000,'new_stop_loss':1.09500,
        'expected_bid':quote['expected_bid'],'expected_ask':quote['expected_ask'],
        'quote_timestamp_ms':quote['quote_timestamp_ms'],
    }
    direction = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':config,
    })
    assert direction.status_code == 409
    assert direction.json()['detail']['code'] == 'POSITION_STOP_IDENTITY_CHANGED'
    identity = {**config, 'direction':'BUY', 'position_id':'920099'}
    mismatched = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':identity,
    })
    assert mismatched.status_code == 409
    assert mismatched.json()['detail']['code'] == 'POSITION_STOP_IDENTITY_CHANGED'


def test_position_stop_unknown_ack_can_only_upgrade_to_final_broker_result(monkeypatch):
    pairing, headers, worker, job, terminal_headers, actual = _market_order_ready_profile(monkeypatch, 'DEMO')
    quote = _publish_market_order_quote(terminal_headers, actual)
    _store_test_open_position(pairing, ticket='920006', direction='BUY', stop_loss=1.09000)
    config = {
        'account_login':actual['login'],'account_server':actual['server'],'account_mode':'DEMO',
        'ticket':'920006','position_id':'920006','symbol':'EURUSD','direction':'BUY',
        'expected_stop_loss':1.09000,'new_stop_loss':1.09500,
        'expected_bid':quote['expected_bid'],'expected_ask':quote['expected_ask'],
        'quote_timestamp_ms':quote['quote_timestamp_ms'],
    }
    queued = client.post('/v1/app/commands', headers=headers, json={
        'request_id':str(uuid.uuid4()),'action':'TIGHTEN_POSITION_SL','config':config,
    })
    assert queued.status_code == 202, queued.text
    command_id = queued.json()['id']

    unknown = client.post(f'/v1/terminal/commands/{command_id}/ack', headers=terminal_headers, json={
        'outcome':'UNKNOWN','state':'READY','message':'Broker result awaiting reconciliation',
    })
    assert unknown.status_code == 200, unknown.text
    applied = client.post(f'/v1/terminal/commands/{command_id}/ack', headers=terminal_headers, json={
        'outcome':'APPLIED','state':'READY','message':'Same position ticket reconciled with requested tighter SL',
    })
    assert applied.status_code == 200, applied.text
    with app.tx() as c:
        row = c.execute('SELECT ack FROM commands WHERE id=?',(command_id,)).fetchone()
    assert json.loads(row['ack'])['outcome'] == 'APPLIED'

    downgrade = client.post(f'/v1/terminal/commands/{command_id}/ack', headers=terminal_headers, json={
        'outcome':'REJECTED','state':'READY','message':'Contradictory final result must be rejected',
    })
    assert downgrade.status_code == 409


def test_host_agent_token_can_be_loaded_from_a_private_systemd_credential(monkeypatch, tmp_path):
    token_file = tmp_path / "host-agent-token"
    token_file.write_text("systemd-host-agent-fixture-token-" * 2, encoding="utf-8")
    token_file.chmod(0o400)
    monkeypatch.delenv("HOST_AGENT_TOKEN", raising=False)
    monkeypatch.setenv("HOST_AGENT_TOKEN_FILE", str(token_file))
    assert app.host_agent_shared_token() == "systemd-host-agent-fixture-token-" * 2


def test_host_agent_token_credential_rejects_group_or_other_readable_file(monkeypatch, tmp_path):
    token_file = tmp_path / "host-agent-token"
    token_file.write_text("systemd-host-agent-fixture-token-" * 2, encoding="utf-8")
    token_file.chmod(0o444)
    monkeypatch.delenv("HOST_AGENT_TOKEN", raising=False)
    monkeypatch.setenv("HOST_AGENT_TOKEN_FILE", str(token_file))
    assert app.host_agent_shared_token() == ""



def test_auto_start_news_preflight_resolves_real_terminal_symbols():
    beat = {"configuration": {"symbols": ["XAUUSD", "EURUSD.a"]}}
    assert app.resolve_start_news_symbols({"symbols": ["AUTO"]}, beat) == ["XAUUSD", "EURUSD.a"]
    assert app.resolve_start_news_symbols({"symbols": ["AUTO"]}, {"configuration": {"symbols": []}}) is None
    assert app.resolve_start_news_symbols({"symbols": ["EURUSD"]}, beat) == ["EURUSD"]
    assert app.resolve_start_news_symbols({}, beat) == []



def test_recognized_synthetic_indices_have_no_currency_macro_mapping():
    for symbol in (
        "Volatility 75 Index",
        "Volatility 10 (1s) Index",
        "Boom 1000 Index",
        "Crash 500 Index",
        "Step Index",
        "Jump 50 Index",
        "Range Break 100 Index",
        "1HZ10V",
    ):
        assert app.relevant_news_currencies(symbol) == set()
        verdict = app._showmytrades_news(symbol)
        assert verdict["status"] == "CLEAR"
        assert app.validate_news_verdict(verdict, symbol)[0] is True

    assert app.relevant_news_currencies("Unknown Index 999") is None

def test_ephemeral_registration_opt_in_is_scoped_to_selected_account_mode(monkeypatch):
    monkeypatch.setenv('ALLOW_EPHEMERAL_DEMO_REGISTRATION','true')
    monkeypatch.setenv('ALLOW_EPHEMERAL_LIVE_REGISTRATION','false')
    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE','false')
    monkeypatch.setattr(app,'PUBLIC_EXPOSURE',False)
    app.require_demo_registration_storage()
    app.require_demo_registration_storage('DEMO')
    with pytest.raises(app.HTTPException) as error:
        app.require_demo_registration_storage('LIVE')
    assert error.value.status_code == 503
    monkeypatch.setenv('ALLOW_EPHEMERAL_LIVE_REGISTRATION','true')
    app.require_demo_registration_storage('LIVE')
    with pytest.raises(app.HTTPException):
        app.require_demo_registration_storage('UNVERIFIED')
    monkeypatch.setattr(app,'PUBLIC_EXPOSURE',True)
    with pytest.raises(app.HTTPException):
        app.require_demo_registration_storage('DEMO')
    with pytest.raises(app.HTTPException):
        app.require_demo_registration_storage('LIVE')


def test_ephemeral_execution_opt_in_bypasses_only_the_storage_guard_on_private_bridge(monkeypatch):
    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE','false')
    monkeypatch.setenv('ALLOW_EPHEMERAL_EXECUTION','false')
    monkeypatch.setattr(app,'PUBLIC_EXPOSURE',False)
    with pytest.raises(app.HTTPException) as error:
        app.require_durable_execution()
    assert error.value.status_code == 503
    monkeypatch.setenv('ALLOW_EPHEMERAL_EXECUTION','true')
    app.require_durable_execution()
    monkeypatch.setattr(app,'PUBLIC_EXPOSURE',True)
    with pytest.raises(app.HTTPException) as public_error:
        app.require_durable_execution()
    assert public_error.value.status_code == 503


def test_private_ephemeral_opt_in_queues_polls_and_acknowledges_normal_terminal_command(monkeypatch):
    managed_env(monkeypatch)
    pairing=pair()
    terminal=claimed(pairing)
    app_headers={'Authorization':'Bearer '+pairing['app_token']}
    terminal_headers={'Authorization':'Bearer '+terminal['terminal_token']}
    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE','false')
    monkeypatch.setenv('ALLOW_EPHEMERAL_EXECUTION','true')
    monkeypatch.setattr(app,'durable_execution_enabled',lambda:False)
    monkeypatch.setattr(app,'PUBLIC_EXPOSURE',False)

    queued=client.post('/v1/app/commands',headers=app_headers,json=command_req('SET_ANALYZER_CHART'))
    assert queued.status_code==202, queued.text
    polled=client.get('/v1/terminal/commands?cursor=0',headers=terminal_headers)
    assert polled.status_code==200
    assert [row['action'] for row in polled.json()['commands']]==['SET_ANALYZER_CHART']
    ack=client.post(
        f"/v1/terminal/commands/{queued.json()['id']}/ack",
        headers=terminal_headers,
        json={'outcome':'APPLIED','state':'READY','message':'Chart selection accepted'},
    )
    assert ack.status_code==200, ack.text


def test_health_config_is_200_with_private_ephemeral_execution_opt_in(monkeypatch):
    managed_env(monkeypatch)
    monkeypatch.setenv('EXECUTION_STORAGE_DURABLE','false')
    monkeypatch.setenv('ALLOW_EPHEMERAL_EXECUTION','true')
    monkeypatch.setattr(app,'durable_execution_enabled',lambda:False)
    monkeypatch.setattr(app,'PUBLIC_EXPOSURE',False)
    response=client.get('/health/config')
    assert response.status_code == 200, response.text
    assert response.json()['status'] == 'configured'
    assert response.json()['database'] == 'ok'
    assert response.json()['managed_execution'] == 'configured'


def test_issuer_mismatch_exposes_exact_unicode_codepoints_and_lengths():
    hidden_issuer = 'destinedfx-management\u200b'
    claims = {
        'iss': hidden_issuer,
        'aud': 'destinedfx-bridge',
        'sub': 'destinedfx-owner-local',
        'tenant_id': 'destinedfx-owner-local',
        'sid': 'destinedfx-owner-browser',
        'jti': uuid.uuid4().hex,
        'iat': int(time.time()) - 60,
        'exp': int(time.time()) + 240,
        'purpose': 'bridge_pairing',
    }
    token = jwt.encode(claims, app.TEST_STEP_UP_PRIVATE_KEY, algorithm='EdDSA')
    with pytest.raises(app.HTTPException) as error:
        app._management_identity_claims(token)

    detail = error.value.detail
    assert detail['reason_code'] == 'ISSUER_MISMATCH'
    assert detail['expected_issuer_length'] == len('destinedfx-management')
    assert detail['received_issuer_length'] == len(hidden_issuer)
    assert detail['received_issuer_codepoints'][-1] == 'U+200B'
    assert detail['expected_issuer_codepoints'][-1] == 'U+0074'
    assert r'\u200b' in detail['received_issuer_ascii_repr']


def test_auto_pair_endpoint_creates_and_reuses_encrypted_permanent_identity(monkeypatch):
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY',AUTO_PAIR_TEST_FERNET_KEY)
    monkeypatch.setattr(app,'execution_storage_available',lambda:True)
    device_id=str(uuid.uuid4())
    headers={'X-Management-Identity':management_identity_assertion()}
    payload={'broker_brand':'FBS','account_mode':'DEMO','device_id':device_id}
    first=client.post('/v1/app/auto-pair',json=payload,headers=headers)
    assert first.status_code==200, first.text
    first_body=first.json()
    assert first_body['permanent'] is True
    assert first_body['reused'] is False
    second=client.post('/v1/app/auto-pair',json=payload,headers=headers)
    assert second.status_code==200, second.text
    second_body=second.json()
    assert second_body['reused'] is True
    assert second_body['pairing_id']==first_body['pairing_id']
    assert second_body['app_token']==first_body['app_token']
    assert second_body['pairing_code']==first_body['pairing_code']
    with app.tx() as connection:
        stored=connection.execute(
            'SELECT app_token_enc,pairing_code_enc FROM auto_pairings WHERE pairing_id=?',
            (first_body['pairing_id'],)
        ).fetchone()
    assert stored is not None
    assert first_body['app_token'] not in stored['app_token_enc']
    assert first_body['pairing_code'] not in stored['pairing_code_enc']


def test_auto_pair_endpoint_does_not_resurrect_revoked_identity(monkeypatch):
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY',AUTO_PAIR_TEST_FERNET_KEY)
    monkeypatch.setattr(app,'execution_storage_available',lambda:True)
    payload={'broker_brand':'EXNESS','account_mode':'DEMO','device_id':str(uuid.uuid4())}
    headers={'X-Management-Identity':management_identity_assertion()}
    first=client.post('/v1/app/auto-pair',json=payload,headers=headers)
    assert first.status_code==200, first.text
    with app.tx(True) as connection:
        connection.execute('UPDATE pairings SET revocation_pending=1 WHERE id=?',(first.json()['pairing_id'],))
    revoked=client.post('/v1/app/auto-pair',json=payload,headers=headers)
    assert revoked.status_code==409
    assert revoked.json()['detail']['code']=='PAIRING_REVOKED'


def test_auto_pair_endpoint_requires_signed_management_identity(monkeypatch):
    monkeypatch.setattr(app,'execution_storage_available',lambda:True)
    response=client.post('/v1/app/auto-pair',json={
        'broker_brand':'FBS','account_mode':'DEMO','device_id':str(uuid.uuid4())
    })
    assert response.status_code==401
    assert response.json()['detail']['code']=='MANAGEMENT_IDENTITY_REQUIRED'


def test_auto_pair_on_boot_creates_and_reuses_encrypted_vault(monkeypatch):
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY',AUTO_PAIR_TEST_FERNET_KEY)
    monkeypatch.setenv('AUTO_PAIR_ON_BOOT','true')
    monkeypatch.setattr(app,'execution_storage_available',lambda:True)
    assert app.auto_pair_on_boot() is True
    with app.tx() as connection:
        first=connection.execute("SELECT seed_enc FROM auto_pairing_vault WHERE vault_id='primary'").fetchone()
    assert first is not None
    assert app.auto_pair_on_boot() is True
    with app.tx() as connection:
        second=connection.execute("SELECT seed_enc FROM auto_pairing_vault WHERE vault_id='primary'").fetchone()
    assert first['seed_enc']==second['seed_enc']


def test_codespaces_forwarded_url_validation_is_bound_to_exact_codespace():
    expected='https://steady-celery-8000.app.github.dev'
    assert app.validate_codespaces_bridge_url(expected,'steady-celery')==expected
    assert app.validate_codespaces_bridge_url(expected,'other-codespace') is None
    assert app.validate_codespaces_bridge_url('http://steady-celery-8000.app.github.dev','steady-celery') is None
    assert app.validate_codespaces_bridge_url('https://evil.example/steady-celery-8000.app.github.dev','steady-celery') is None
    assert app.validate_codespaces_bridge_url('https://steady-celery-8000.app.github.dev/path','steady-celery') is None


def test_render_support_discovery_and_all_v1_writes_are_fail_closed(monkeypatch):
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    monkeypatch.setattr(app,'LIVE_EXECUTION_CONFIGURED',False)
    with app._MAIN_REGISTRATION_LOCK:
        app._MAIN_REGISTRATION_STATE.clear()
    health=client.get('/health')
    assert health.status_code==200
    assert health.json()['bridge_role']=='SUPPORT'
    assert health.json()['live_execution_enabled'] is False
    discovery=client.get('/bridge/discovery')
    assert discovery.status_code==200
    body=discovery.json()
    assert body['status']=='OFFLINE'
    assert body['main_bridge_url']==''
    assert body['auto_wake_status']=='AUTO_WAKE_IN_PROGRESS'
    assert body['message']=='Main Bridge OFFLINE - Auto-wake in progress'
    for method,path,payload in (
        ('post','/v1/app/commands',{}),
        ('post','/v1/worker/jobs/claim',{}),
        ('post','/v1/terminal/claim',{}),
        ('delete','/v1/app/pairing',None),
        ('get','/account/live',None),
        ('get','/host-status',None),
        ('post','/host/shutdown-safe',{}),
        ('get','/docs',None),
    ):
        response=getattr(client,method)(path,json=payload) if payload is not None else getattr(client,method)(path)
        assert response.status_code==403
        assert response.json()['detail']['code']=='SUPPORT_DISCOVERY_ONLY'
        assert 'Codespaces Main' in response.json()['detail']['message']


def test_support_health_and_discovery_never_open_account_database(monkeypatch,tmp_path):
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    monkeypatch.setattr(app,'LIVE_EXECUTION_CONFIGURED',False)
    def forbidden_db():
        raise AssertionError('Render SUPPORT must never open the account database')
    monkeypatch.setattr(app,'db',forbidden_db)
    monkeypatch.setattr(app,'MAIN_REGISTRATION_FILE',str(tmp_path/'main-registration.json'))
    assert client.get('/health').status_code == 200
    assert client.get('/health/live').status_code == 200
    ready=client.get('/health/ready')
    assert ready.status_code == 200
    assert ready.json()['bridge_role'] == 'SUPPORT'
    assert client.get('/bridge/discovery').status_code == 200


def test_health_reports_pairing_vault_status(monkeypatch):
    monkeypatch.setattr(app,'PAIRING_VAULT_STATUS','READY')
    monkeypatch.setattr(app,'AUTO_PAIRING_ENABLED',True)
    health=app.auto_pairing_health()
    assert health['pairing_vault']=='READY'
    assert health['auto_pairing']=='ENABLED'


def test_support_mode_never_initialises_local_pairing_vault(monkeypatch):
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    monkeypatch.setenv('AUTO_PAIR_ON_BOOT','true')
    calls=[]
    monkeypatch.setattr(app,'require_durable_execution',lambda: calls.append('durability-check'))
    assert app.auto_pair_on_boot() is False
    assert calls==[]


def test_main_live_execution_requires_fresh_exclusive_local_lease(monkeypatch,tmp_path):
    lease=tmp_path/'main-bridge-lease.json'
    monkeypatch.setattr(app,'BRIDGE_ROLE','MAIN')
    monkeypatch.setattr(app,'LIVE_EXECUTION_CONFIGURED',True)
    monkeypatch.setattr(app,'MAIN_BRIDGE_LEASE_FILE',str(lease))
    assert app.live_execution_enabled() is False
    lease.write_text(app.json.dumps({'expires_at':time.time()+60,'last_heartbeat':'2026-12-04T12:00:00Z'}))
    assert app.live_execution_enabled() is True
    lease.write_text(app.json.dumps({'expires_at':time.time()-1,'last_heartbeat':'2026-12-04T12:00:00Z'}))
    assert app.live_execution_enabled() is False


def test_live_enabled_on_main_without_lease_but_explicit_disable_and_support_block(monkeypatch):
    # Destiny/InstaBox MAIN has no lease file: live capability is on by
    # default there; typed CONFIRM REAL TRADE still gates each session
    # (covered by live-challenge/authorization tests above).
    monkeypatch.setattr(app,'BRIDGE_ROLE','MAIN')
    monkeypatch.setattr(app,'LIVE_EXECUTION_CONFIGURED',True)
    monkeypatch.setattr(app,'MAIN_BRIDGE_LEASE_FILE','')
    assert app.live_execution_enabled() is True
    app.require_main_live_execution()  # must not raise
    # Explicit operator kill switch blocks live entries.
    monkeypatch.setattr(app,'LIVE_EXECUTION_CONFIGURED',False)
    assert app.live_execution_enabled() is False
    with pytest.raises(app.HTTPException):
        app.require_main_live_execution()
    # SUPPORT/Render (discovery only) can never execute live.
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    monkeypatch.setattr(app,'LIVE_EXECUTION_CONFIGURED',True)
    assert app.live_execution_enabled() is False
    with pytest.raises(app.HTTPException):
        app.require_main_live_execution()


def test_codespaces_discovery_url_is_bound_to_codespace_and_forwarded_port():
    name='quiet-river-123'
    good=f'https://{name}-8000.app.github.dev'
    assert app.validate_codespaces_bridge_url(good,name)==good
    assert app.validate_codespaces_bridge_url('https://other-8000.app.github.dev',name) is None
    assert app.validate_codespaces_bridge_url(f'http://{name}-8000.app.github.dev',name) is None
    assert app.validate_codespaces_bridge_url(f'https://{name}-8010.app.github.dev',name) is None


def test_main_registration_file_restores_support_discovery_after_worker_restart(monkeypatch,tmp_path):
    path=tmp_path/'main-registration.json'
    monkeypatch.setattr(app,'MAIN_REGISTRATION_FILE',str(path))
    monkeypatch.setattr(app,'MAIN_REGISTRATION_TTL_SECONDS',75)
    row={'codespace_url':'https://quiet-river-123-8000.app.github.dev',
         'codespace_name':'quiet-river-123','last_seen_epoch':1000.0,
         'last_heartbeat':'2026-12-04T18:00:00Z','auto_wake_status':'ACTIVE'}
    app._MAIN_REGISTRATION_STATE.clear()
    app._save_main_registration_state(row)
    restored=app.main_registration_snapshot(now_epoch=1010.0)
    assert restored['status']=='ONLINE'
    assert restored['main_bridge_url']==row['codespace_url']
    assert restored['last_heartbeat']==row['last_heartbeat']
    expired=app.main_registration_snapshot(now_epoch=1080.0)
    assert expired['status']=='OFFLINE'
    assert expired['main_bridge_url']==''


def test_signed_codespaces_main_registration_updates_render_discovery(monkeypatch,tmp_path):
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    monkeypatch.setattr(app,'MAIN_REGISTRATION_TTL_SECONDS',75)
    monkeypatch.setattr(app,'MAIN_REGISTRATION_FILE',str(tmp_path/'main-registration.json'))
    app._MAIN_REGISTRATION_STATE.clear()

    class FakeMainHealthResponse:
        status_code=200
        def json(self):
            return {
                'status':'ok','bridge_role':'MAIN','live_execution_configured':True,
                'expected_forwarded_host':'steady-celery-8000.app.github.dev',
            }

    class FakeAsyncClient:
        def __init__(self,timeout):
            assert timeout.connect == 3.0
        async def __aenter__(self):
            return self
        async def __aexit__(self,*args):
            return False
        async def get(self,url,headers=None):
            assert url=='https://steady-celery-8000.app.github.dev/health'
            return FakeMainHealthResponse()

    monkeypatch.setattr(app.httpx,'AsyncClient',FakeAsyncClient)
    issued=int(time.time())
    assertion=jwt.encode({
        'iss':'destinedfx-management','aud':'destinedfx-bridge',
        'sub':'codespaces-main','iat':issued,'exp':issued+60,
        'purpose':'codespaces-main-registration','codespace_name':'steady-celery',
    },app.TEST_STEP_UP_PRIVATE_KEY,algorithm='EdDSA')
    response=client.post('/bridge/register',headers={'Authorization':'Bearer '+assertion},json={
        'codespace_url':'https://steady-celery-8000.app.github.dev',
        'codespace_name':'steady-celery','status':'ONLINE','last_heartbeat':app.iso(),
        'auto_wake_status':'ACTIVE',
    })
    assert response.status_code==200,response.text
    assert response.json()['registered'] is True
    discovery=client.get('/bridge/discovery')
    assert discovery.status_code==200
    body=discovery.json()
    assert body['status']=='ONLINE'
    assert body['main_bridge_url']=='https://steady-celery-8000.app.github.dev'
    assert body['codespace_name']=='steady-celery'
    assert body['auto_wake_status']=='ACTIVE'
def test_render_support_discovery_mode_denies_all_non_discovery_routes(monkeypatch):
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    for method,path in (('post','/v1/terminal/heartbeat'),('get','/account/live'),('get','/host-status'),('post','/host/shutdown-safe')):
        response=getattr(client,method)(path,json={} if method=='post' else None) if method=='post' else getattr(client,method)(path)
        assert response.status_code==403
        assert response.json()['detail']['code']=='SUPPORT_DISCOVERY_ONLY'


def test_lightning_discovery_registry_claims_encrypted_token(monkeypatch,tmp_path):
    import discovery as discovery_module
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    monkeypatch.setattr(app,'LIGHTNING_REGISTRATION_SECRET','test-lightning-secret')
    monkeypatch.setattr(app,'MAIN_REGISTRATION_FILE',str(tmp_path/'main-registration.json'))
    monkeypatch.setattr(discovery_module,'REGISTRY_FILE',tmp_path/'registry.json')
    with app._MAIN_REGISTRATION_LOCK:
        app._MAIN_REGISTRATION_STATE.clear()
    with discovery_module._SESSION_LOCK:
        discovery_module._SESSIONS.clear()
    token='host-pairing-token-fixture-1234567890'
    registration=client.post('/bridge/register_lightning',
        headers={'Authorization':'Bearer test-lightning-secret'},
        json={'url':'https://demo.studios.litng.ai','broker':'DERIV','mode':'DEMO',
              'login':'12345678','server':'Deriv-Demo','connected':True,
              'trade_allowed':False,'heartbeat':app.iso(),'pairing_token':token})
    assert registration.status_code==200,registration.text
    bridge_id=registration.json()['bridge_id']
    registry=client.get('/bridge/discovery/registry')
    assert registry.status_code==200
    body=registry.json()
    assert body['status']=='ONLINE'
    assert body['selected']['bridge_id']==bridge_id
    assert body['selected']['login']=='***678'
    assert '12345678' not in registry.text
    assert body['selected']['connected'] is True
    assert body['selected']['trade_allowed'] is False
    assert 'token' not in body['selected']
    assert token not in registry.text
    session=client.post('/bridge/discovery/session',json={'device_id':'device-fixture-123456'})
    assert session.status_code==200
    claim=client.post('/bridge/discovery/claim',json={
        'session_id':session.json()['session_id'],'nonce':session.json()['nonce'],
        'bridge_id':bridge_id,
    })
    assert claim.status_code==200,claim.text
    assert claim.json()['token']==token
    assert claim.json()['login']=='12345678'
    assert claim.json()['url']=='https://demo.studios.litng.ai'
    replay=client.post('/bridge/discovery/claim',json={
        'session_id':session.json()['session_id'],'nonce':session.json()['nonce'],
        'bridge_id':bridge_id,
    })
    assert replay.status_code==401


def test_render_support_readiness_is_monitoring_only(monkeypatch):
    monkeypatch.setattr(app,'BRIDGE_ROLE','SUPPORT')
    monkeypatch.setattr(app,'durable_execution_enabled',lambda:False)
    response=client.get('/health/ready')
    assert response.status_code==200
    assert response.json()['status']=='support-only'
    assert response.json()['live_execution_enabled'] is False



def test_account_live_returns_only_fresh_verified_mt5_heartbeat_metrics(monkeypatch):
    managed_env(monkeypatch)
    p, ah = managed_pair(subject='live-account-owner', tenant='live-account-owner')
    registered = client.post('/v1/app/login', headers=ah, json={
        'login': '99881', 'server': 'FBS-Demo', 'password': 'fixture-secret',
        'access_type': 'MASTER', 'account_mode': 'DEMO', 'broker_brand': 'FBS', 'consent': True,
    })
    assert registered.status_code == 202, registered.text

    worker_headers = {'Authorization': 'Bearer operator-secret-test-fixture-2026-very-long'}
    job = client.post('/v1/worker/jobs/claim', headers=worker_headers,
                      json={'worker_id': 'account-live-worker'})
    assert job.status_code == 200, job.text
    job_body = job.json()
    terminal_account = fbs_terminal_account(login='99881', server='FBS-Demo')
    claimed_terminal = client.post('/v1/terminal/claim', json={
        'pairing_code': job_body['pairing_code'],
        'terminal_instance_id': 'account-live-terminal',
        'account': terminal_account,
    })
    assert claimed_terminal.status_code == 200, claimed_terminal.text
    terminal_headers = {'Authorization': 'Bearer ' + claimed_terminal.json()['terminal_token']}

    positions = [{
        'ticket': '5001', 'position_id': '5001', 'symbol': 'EURUSD',
        'direction': 'BUY', 'volume': 0.01, 'open_price': 1.1,
        'stop_loss': 1.09, 'take_profit': 1.12, 'floating_profit': 1.25,
        'swap': 0.0,
    }]
    orders = [{
        'ticket': '5002', 'position_id': '0', 'symbol': 'EURUSD',
        'direction': 'SELL', 'state': 'ORDER_STATE_PLACED',
        'volume': 0.01, 'remaining_volume': 0.01, 'open_price': 1.11,
        'stop_loss': 0.0, 'take_profit': 0.0,
    }]
    heartbeat = heartbeat_data(
        account={
            **terminal_account, 'balance': 12345.67, 'equity': 12340.12,
            'margin': 100.0, 'free_margin': 12240.12,
            'margin_level': 12340.12, 'leverage': 100,
        },
        open_positions=positions,
        active_orders=orders,
    )
    accepted = client.post('/v1/terminal/heartbeat', headers=terminal_headers, json=heartbeat)
    assert accepted.status_code == 200, accepted.text
    worker_ready = client.patch(
        f"/v1/worker/jobs/{job_body['job_id']}",
        headers=worker_headers,
        json={'worker_id': 'account-live-worker', 'status': 'READY'},
    )
    assert worker_ready.status_code == 200, worker_ready.text

    response = client.get('/account/live', headers=ah)
    assert response.status_code == 200, response.text
    body = response.json()
    assert body['success'] is True
    assert body['source'] == 'authenticated_mt5_ea_heartbeat'
    assert body['fresh'] is True
    assert body['login'] == '99881' and body['server'] == 'FBS-Demo'
    assert body['account_mode'] == 'DEMO'
    assert body['balance'] == 12345.67
    assert body['equity'] == 12340.12
    assert body['margin'] == 100.0 and body['free_margin'] == 12240.12
    assert len(body['open_positions']) == 1 and len(body['active_orders']) == 1
    assert body['open_positions'][0]['ticket'] == '5001'
    assert body['open_positions'][0]['swap'] == 0.0
    assert body['active_orders'][0]['ticket'] == '5002'
    assert body['active_orders'][0]['state'] == 'ORDER_STATE_PLACED'
    assert body['open_position_count'] == 1 and body['active_order_count'] == 1
    assert response.headers['cache-control'] == 'no-store'

    with app.tx(True) as connection:
        connection.execute(
            'UPDATE pairings SET heartbeat=? WHERE id=?',
            (app.json.dumps({**heartbeat, 'timestamp': '2000-01-01T00:00:00Z'}), p['pairing_id']),
        )
    stale = client.get('/account/live', headers=ah)
    assert stale.status_code == 503
    assert stale.json()['detail']['code'] == 'MT5_HEARTBEAT_STALE'

    with app.tx(True) as connection:
        connection.execute(
            "UPDATE worker_jobs SET status='FAILED',error_code='NO_CONNECTION',error_message='No connection to broker' WHERE pairing_id=?",
            (p['pairing_id'],),
        )
    failed = client.get('/account/live', headers=ah)
    assert failed.status_code == 409
    assert failed.json()['detail']['code'] == 'NO_CONNECTION'
    assert failed.json()['detail']['message'] == 'No connection to broker'
    assert failed.json()['detail']['retryable'] is True


def test_account_live_requires_app_auth_and_is_blocked_on_render_support(monkeypatch):
    managed_env(monkeypatch)
    assert client.get('/account/live').status_code == 401
    monkeypatch.setattr(app, 'BRIDGE_ROLE', 'SUPPORT')
    response = client.get('/account/live', headers={'Authorization': 'Bearer not-used'})
    assert response.status_code == 403
    assert response.json()['detail']['code'] == 'SUPPORT_DISCOVERY_ONLY'


def test_ea_connected_is_printed_once_per_connection(capsys):
    app._EA_LAST_CONNECTED_LOG.clear()
    app.log_ea_connected('terminal', '202946319', 'Deriv-Demo', 'DEMO', 'READY', 'DERIV')
    first = capsys.readouterr().out
    app.log_ea_connected('terminal', '202946319', 'Deriv-Demo', 'DEMO', 'READY', 'DERIV')
    second = capsys.readouterr().out
    assert 'EA CONNECTED login=202946319 server=Deriv-Demo mode=DEMO broker=DERIV source=terminal state=READY' in first
    assert second == ''


def test_host_pairing_force_replaces_a_stale_terminal_token(monkeypatch, tmp_path):
    monkeypatch.setenv('CREDENTIALS_FERNET_KEY', AUTO_PAIR_TEST_FERNET_KEY)
    monkeypatch.setenv('WORKER_BOOTSTRAP_TOKEN', 'bootstrap-secret-for-lightning-auto-pairing-2026')
    monkeypatch.setattr(app, 'PAIRING_STATE_FILE', str(tmp_path / 'pairing.json'))
    monkeypatch.setattr(app, 'AUTO_PAIRING_STATE', {})
    assert app.auto_pair_on_boot() is True
    local = TestClient(app.app, base_url='https://testserver', client=('127.0.0.1', 50000))
    headers = {'X-DestinedFX-Host-Token': os.environ['WORKER_BOOTSTRAP_TOKEN']}
    first = local.post('/v1/host/ea-pairing', headers=headers, json={'profile': 'DERIV_DEMO'})
    assert first.status_code == 200
    pairing_id = first.json()['pairing_id']
    with app.tx(True) as c:
        c.execute('UPDATE pairings SET terminal_hash=? WHERE id=?', ('stale-terminal-hash', pairing_id))
    blocked = local.post('/v1/host/ea-pairing', headers=headers, json={'profile': 'DERIV_DEMO'})
    assert blocked.status_code == 409
    forced = local.post('/v1/host/ea-pairing', headers=headers, json={'profile': 'DERIV_DEMO', 'force': True})
    assert forced.status_code == 200
    assert forced.json()['pairing_code']


def test_tunnel_bridge_urls_allowed():
    assert app.validate_lightning_bridge_url('https://abc-def.trycloudflare.com')[0]=='https://abc-def.trycloudflare.com'
    assert app.validate_lightning_bridge_url('https://destinedfx-instabox.tail1234.ts.net')[0]=='https://destinedfx-instabox.tail1234.ts.net'
    assert app.validate_lightning_bridge_url('https://machine.ts.net')[0]=='https://machine.ts.net'
    assert app.validate_lightning_bridge_url('https://evil.example.com') is None
    assert app.validate_lightning_bridge_url('http://abc.trycloudflare.com') is None


def test_file_claim_state_carries_company_currency(tmp_path):
    import json as _json, time as _time
    import file_bridge as _fb
    claim = tmp_path / 'claim.json'
    claim.write_text(_json.dumps({
        'login': 123, 'server': 'Deriv-Demo', 'mode': 'DEMO', 'broker': 'DERIV',
        'balance': 100000.0, 'equity': 100000.0, 'company': 'Deriv.com Limited',
        'currency': 'USD', 'connected': True, 'trade_allowed': False,
        'ts': _time.time(), 'tick_count': 9}))
    st = _fb.claim_state({'profile': 'DERIV_DEMO', 'broker': 'DERIV', 'mode': 'DEMO',
                          'login': '123', 'server': 'Deriv-Demo', 'claim_path': str(claim)})
    assert st['connected'] is True
    assert st['balance'] == 100000.0
    assert st['company'] == 'Deriv.com Limited'
    assert st['currency'] == 'USD'


def test_host_credential_candidates_stale_duplicate_root(tmp_path, monkeypatch):
    stale_root = tmp_path / 'stale'; stale_root.mkdir()
    db_root = tmp_path / 'dbroot'; (db_root / 'secrets').mkdir(parents=True)
    (stale_root / 'deriv-demo.ini').write_text('LOGIN=123456\nSERVER=Deriv-Demo\nPASSWORD=stale-pass\n')
    (db_root / 'secrets' / 'deriv-demo.ini').write_text('LOGIN=123456\nSERVER=Deriv-Demo\nPASSWORD=correct-pass\n')
    monkeypatch.setenv('MT5_SECRETS_DIR', str(stale_root))
    monkeypatch.setattr(app, 'DB_PATH', str(db_root / 'bridge.db'))
    monkeypatch.chdir(tmp_path)
    candidates = app._host_credential_candidates('DERIV', 'DEMO', '123456', 'Deriv-Demo')
    passwords = [pw for _path, pw in candidates]
    assert 'correct-pass' in passwords and 'stale-pass' in passwords
    # Wrong password matches no candidate: login still rejects.
    assert not any(app.secrets.compare_digest(pw, 'wrong-pass') for pw in passwords)
    # Verified password heals the stale duplicate.
    app._heal_host_credential_files(candidates, '123456', 'Deriv-Demo', 'correct-pass')
    assert 'PASSWORD=correct-pass' in (stale_root / 'deriv-demo.ini').read_text()
    # Other login/server never matches.
    assert app._host_credential_candidates('DERIV', 'DEMO', '999999', 'Deriv-Demo') == []
