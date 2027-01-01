
import asyncio, signal, os, secrets, hashlib, hmac, json, time, math, uuid, ipaddress, urllib.request, urllib.error, base64
import httpx
import re
import threading
import stat
import logging
import subprocess
from datetime import datetime, timezone, timedelta
from contextlib import contextmanager
from functools import lru_cache
from typing import Any
from urllib.parse import urlparse, quote, urlencode
from fastapi import FastAPI, Request, HTTPException, Header, Query, Depends
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field, ConfigDict, StrictBool, StrictFloat, StrictInt, StrictStr, model_validator
from cryptography.fernet import Fernet, InvalidToken
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
import jwt
from jwt import PyJWKClient
# --- Turso shim - use Turbo if set, else local sqlite ---
import sqlite3 as _sqlite3
sqlite3 = _sqlite3
try:
    import libsql
    _TURSO_URL =os.getenv("TURSO_DATABASE_URL")
    _TURSO_TOKEN = os.getenv("TURSO_AUTH_TOKEN")
    if _TURSO_URL and _TURSO_TOKEN:
        def _turso_connect(*args, **kwargs):
            return libsql.connect(_TURSO_URL, auth_token=_TURSO_TOKEN)
            _sqlite3.connect = _turso_connect
except Exception:
    pass
from host_lifecycle import backup_database, cancel_stop, inspect_shutdown_safety, read_status, touch_activity
from pathlib import Path
from quantitative import STRATEGY_RULESETS, analyze_json
from mt5_server_catalog import catalogue_status, is_mt4_only_server, mode_mismatch, search_mt5_servers
from servers_dat_import import (
    MAX_SERVERS_DAT_BYTES, MIN_SERVERS_DAT_BYTES, ServersDatImportError,
    catalogue_paths, install_servers_dat, validate_servers_dat,
)
from pairing_client import PermanentPairingError, ensure_auto_pairing_vault, ensure_permanent_pairing
from catalogue_seed import CatalogueSeedError, ensure_catalogue_seed
import broker_proof
from biquote_client import router as biquote_router
from discovery import router as discovery_router
import file_bridge
import forex_gate
import notifications
try:
    import notifications
except ImportError:
    notifications = None


DB_PATH=os.getenv('BRIDGE_DB_PATH','/data/bridge.sqlite3')
HOST_CONTROL_DIR=os.getenv('DESTINEDFX_HOST_CONTROL_DIR',os.path.join(os.path.dirname(os.path.abspath(DB_PATH)),'runtime'))
PAIRING_STATE_DIR=os.path.join(os.path.dirname(os.path.abspath(DB_PATH)),'pairing')
PAIRING_STATE_FILE=os.path.join(PAIRING_STATE_DIR,'pairing.json')
PUBLIC_URL_FILE=os.path.join(os.path.dirname(os.path.abspath(DB_PATH)),'bridge_public_url.txt')
AUTO_PAIRING_ENABLED=os.getenv('AUTO_PAIRING','true').strip().lower() in ('1','true','yes','on')
AUTO_PAIR_TOKEN_TTL_SECONDS=max(3600,int(os.getenv('AUTO_PAIR_TOKEN_TTL_SECONDS','86400')))
AUTO_PAIR_GRACE_SECONDS=max(60,min(7200,int(os.getenv('AUTO_PAIR_ROTATE_GRACE_SECONDS','3600'))))
AUTO_PAIRING_STATE={}
PAIRING_VAULT_STATUS='UNKNOWN'


def secret_value(name):
    """Resolve a secret from the process environment or a protected systemd credential file."""
    value=os.getenv(name,'').strip()
    if value:
        return value
    credential=os.getenv(name+'_FILE','').strip()
    if not credential:
        return ''
    fd=None
    try:
        fd=os.open(credential,os.O_RDONLY|getattr(os,'O_NOFOLLOW',0)|getattr(os,'O_CLOEXEC',0))
        info=os.fstat(fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_nlink!=1
                or stat.S_IMODE(info.st_mode)&0o077
                or info.st_uid not in (0,os.geteuid())):
            return ''
        with os.fdopen(fd,'r',encoding='utf-8') as stream:
            fd=None
            return stream.read(8193).strip()
    except (OSError,UnicodeError):
        return ''
    finally:
        if fd is not None:
            os.close(fd)
def text_setting(name):
    """Resolve non-secret multiline configuration from the environment or an owner-managed file."""
    value=os.getenv(name,'')
    if value:
        return value.strip()
    file_path=os.getenv(name+'_FILE','').strip()
    if not file_path:
        return ''
    try:
        fd=os.open(file_path,os.O_RDONLY|getattr(os,'O_NOFOLLOW',0)|getattr(os,'O_CLOEXEC',0))
        with os.fdopen(fd,'r',encoding='utf-8') as stream:
            return stream.read(16385).strip()
    except (OSError,UnicodeError):
        return ''


def configured_host_profile(value=None):
    """Resolve an explicit host profile; an unspecified deployment is never trusted as persistent."""
    configured=os.getenv('BRIDGE_HOST_PROFILE','EPHEMERAL') if value is None else value
    profile=str(configured).strip().upper()
    if profile not in ('PERSISTENT','EPHEMERAL'):
        raise ValueError('BRIDGE_HOST_PROFILE must be PERSISTENT or EPHEMERAL')
    return profile

HOST_PROFILE=configured_host_profile()
HOST_GENERATION=os.getenv('HOST_GENERATION','persistent-default').strip()
if not HOST_GENERATION or len(HOST_GENERATION)>128:
    raise ValueError('HOST_GENERATION must be a bounded non-empty identifier')
HOST_IDLE_TIMEOUT_SECONDS=max(300,min(14400,int(os.getenv('HOST_IDLE_TIMEOUT_SECONDS','14400'))))
# Only an explicit hard-lifetime host (Codespaces start.sh) sets this. A
# restartable persistent terminal (InstaBox) must not self-block START
# 12h after the Bridge process happened to start.
HOST_STARTED_AT_EPOCH_SECONDS=max(0,int(os.getenv('HOST_STARTED_AT_EPOCH_SECONDS','0') or '0'))
HOST_MAX_LIFETIME_SECONDS=max(300,min(43200,int(os.getenv('HOST_MAX_LIFETIME_SECONDS','43200'))))
HOST_WARNING_SECONDS=max(60,min(HOST_MAX_LIFETIME_SECONDS,int(os.getenv('HOST_WARNING_SECONDS','3600'))))
HOST_EMERGENCY_STOP_LEAD_SECONDS=max(60,min(1800,int(os.getenv('HOST_EMERGENCY_STOP_LEAD_SECONDS','600'))))
LIFECYCLE_LOG=logging.getLogger('destinedfx.bridge.host-lifecycle')
_EA_LAST_CONNECTED_LOG={}
_EA_CONNECTED_LOG_LOCK=threading.Lock()

def log_ea_connected(source, login, server, mode, state='', broker='', force=False):
    """Print one visible EA CONNECTED line to bridge.log per connection.

    Heartbeats repeat every few seconds; a log line on every beat is noise.
    Re-log after a 60-second gap so a reconnect is visible.
    """
    key=(str(source), str(login), str(server), str(mode), str(broker))
    now=time.time()
    with _EA_CONNECTED_LOG_LOCK:
        last=_EA_LAST_CONNECTED_LOG.get(key, 0)
        if not force and now-last < 60:
            return
        _EA_LAST_CONNECTED_LOG[key]=now
    print(f"EA CONNECTED login={login or '?'} server={server or '?'} mode={mode or '?'} "
          f"broker={broker or '?'} source={source} state={state or 'UNKNOWN'}", flush=True)

def host_lifecycle_state(now_epoch=None):
    """Describe the absolute Codespaces lifetime separately from resettable idle timeout."""
    # Hard lifetime exists only on Codespaces (explicit start epoch there).
    # InstaBox/Lightning are restartable: a stale started-at must never
    # block START with HOST_SHUTDOWN_PENDING.
    if HOST_PROFILE != 'EPHEMERAL' or HOST_STARTED_AT_EPOCH_SECONDS <= 0 or not os.getenv('CODESPACES'):
        return {
            'host_lifecycle_status':'PERSISTENT' if HOST_PROFILE == 'PERSISTENT' else 'UNKNOWN',
            'host_started_at_epoch_seconds':HOST_STARTED_AT_EPOCH_SECONDS or None,
            'max_lifetime_seconds':None,
            'host_warning_seconds':HOST_WARNING_SECONDS,
            'host_emergency_stop_lead_seconds':HOST_EMERGENCY_STOP_LEAD_SECONDS,
            'host_expiry_at_epoch_seconds':None,
            'host_remaining_seconds':None,
            'host_shutdown_pending':False,
        }
    current=time.time() if now_epoch is None else float(now_epoch)
    expiry=HOST_STARTED_AT_EPOCH_SECONDS + HOST_MAX_LIFETIME_SECONDS
    remaining=max(0,int(expiry-current))
    pending=remaining <= HOST_EMERGENCY_STOP_LEAD_SECONDS
    warning=remaining <= HOST_WARNING_SECONDS
    return {
        'host_lifecycle_status':'SHUTDOWN_PENDING' if pending else ('WARNING' if warning else 'ACTIVE'),
        'host_started_at_epoch_seconds':HOST_STARTED_AT_EPOCH_SECONDS,
        'max_lifetime_seconds':HOST_MAX_LIFETIME_SECONDS,
        'host_warning_seconds':HOST_WARNING_SECONDS,
        'host_emergency_stop_lead_seconds':HOST_EMERGENCY_STOP_LEAD_SECONDS,
        'host_expiry_at_epoch_seconds':expiry,
        'host_remaining_seconds':remaining,
        'host_shutdown_pending':pending,
    }
ALLOW_LOOPBACK=os.getenv('ALLOW_LOOPBACK_HTTP',os.getenv('ALLOW_LOCAL_HTTP','false')).lower()=='true'
MAX_BODY=int(os.getenv('MAX_BODY_BYTES','2097152'))
PAIR_RATE=int(os.getenv('PAIR_RATE_LIMIT','10'))
OWNER_BOOTSTRAP_RATE=int(os.getenv('OWNER_BOOTSTRAP_RATE_LIMIT','10'))
TOKEN_RATE=int(os.getenv('TOKEN_RATE_LIMIT','180'))
# K3 public-exposure hardening. All of it is inert unless BRIDGE_PUBLIC_EXPOSURE=true.
PUBLIC_EXPOSURE=os.getenv('BRIDGE_PUBLIC_EXPOSURE','false').strip().lower()=='true'
EXPECTED_PUBLIC_HOST=os.getenv('EXPECTED_FORWARDED_HOST','').strip().lower().rstrip('.')
if PUBLIC_EXPOSURE and not EXPECTED_PUBLIC_HOST:
    raise ValueError('BRIDGE_PUBLIC_EXPOSURE requires EXPECTED_FORWARDED_HOST')
IP_RATE=int(os.getenv('IP_RATE_LIMIT','600'))
AUTH_FAIL_LIMIT=int(os.getenv('AUTH_FAIL_LIMIT','10'))
AUTH_FAIL_WINDOW_SECONDS=int(os.getenv('AUTH_FAIL_WINDOW_SECONDS','300'))
LOCKOUT_SECONDS=int(os.getenv('AUTH_LOCKOUT_SECONDS','900'))
BODY_READ_TIMEOUT_SECONDS=float(os.getenv('BODY_READ_TIMEOUT_SECONDS','10'))
BOOTSTRAP_TTL_SECONDS=600
LOOPBACK_HOSTS=('127.0.0.1','::1','localhost')
STALE=int(os.getenv('HEARTBEAT_STALE_SECONDS','15'))
RECOVERY_GRACE=int(os.getenv('HEARTBEAT_RECOVERY_GRACE_SECONDS','120'))
CONNECT_JOB_TTL_SECONDS=600
def _isolation_evidence_verified():
    """Return whether an approved worker has supplied independently verified slot evidence.

    The production default is deliberately fail-closed.  Test fixtures may replace this
    hook to exercise legacy downstream flows without claiming production isolation.
    """
    return False


def _attestation_signature(secret, evidence):
    payload = {key: evidence[key] for key in sorted(evidence) if key != "signature"}
    raw = json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return hmac.new(secret.encode(), raw.encode(), hashlib.sha256).hexdigest()
NEWS_BEFORE=int(os.getenv('NEWS_BLACKOUT_BEFORE_SECONDS','1800'))
NEWS_AFTER=int(os.getenv('NEWS_BLACKOUT_AFTER_SECONDS','1800'))
NEWS_MAX_AGE=min(120,max(1,int(os.getenv('NEWS_MAX_AGE_SECONDS','120'))))
NEWS_CACHE_TTL=min(NEWS_MAX_AGE,max(1,int(os.getenv('NEWS_CACHE_TTL_SECONDS','10'))))
NEWS_PROVIDER_URL=os.getenv('NEWS_PROVIDER_URL','').strip()
NEWS_PROVIDER_TOKEN=secret_value('NEWS_PROVIDER_TOKEN')

def news_provider_configuration():
    """Expose a safe readiness flag without revealing provider URL or bearer token."""
    try:
        parsed=urlparse(NEWS_PROVIDER_URL)
        host=(parsed.hostname or '').lower().rstrip('.')
        configured=bool(
            parsed.scheme.lower()=='https' and host and
            not parsed.username and not parsed.password and
            not parsed.query and not parsed.fragment and
            parsed.path not in ('/.well-known/security.txt',)
        )
        if configured and host in ('showmytrades.com','www.showmytrades.com'):
            configured=parsed.path.rstrip('/')=='/api/public/calendar/v1'
            kind='showmytrades-public-calendar' if configured else 'invalid'
        else:
            kind='custom-json-provider' if configured else 'unconfigured'
        return {'configured':configured,'kind':kind if configured else 'unconfigured'}
    except Exception:
        return {'configured':False,'kind':'unconfigured'}
MANAGEMENT_STEP_UP_PUBLIC_KEY=text_setting('MANAGEMENT_STEP_UP_PUBLIC_KEY')
MANAGEMENT_STEP_UP_ISSUER=os.getenv('MANAGEMENT_STEP_UP_ISSUER','destinedfx-management').strip()
MANAGEMENT_STEP_UP_AUDIENCE=os.getenv('MANAGEMENT_STEP_UP_AUDIENCE','destinedfx-bridge').strip()

def management_step_up_key_fingerprint():
    """Return the configured Ed25519 public-key fingerprint, or empty when invalid/missing."""
    if not MANAGEMENT_STEP_UP_PUBLIC_KEY:
        return ''
    try:
        key=serialization.load_pem_public_key(MANAGEMENT_STEP_UP_PUBLIC_KEY.encode('utf-8'))
        if not isinstance(key,Ed25519PublicKey):
            return ''
        der=key.public_bytes(
            encoding=serialization.Encoding.DER,
            format=serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        return hashlib.sha256(der).hexdigest()
    except Exception:
        return ''

def automatic_pairing_configuration_blockers():
    """Return safe, actionable codes for settings required by auto-pair and worker provisioning."""
    blockers=[]
    if len(secret_value('WORKER_BOOTSTRAP_TOKEN')) < 32:
        blockers.append('WORKER_BOOTSTRAP_TOKEN_REQUIRED')
    if not management_step_up_key_fingerprint():
        blockers.append('MANAGEMENT_STEP_UP_PUBLIC_KEY_REQUIRED')
    raw_key=secret_value('CREDENTIALS_FERNET_KEY')
    try:
        if not raw_key:
            raise ValueError('missing')
        Fernet(raw_key.encode('ascii'))
    except Exception:
        blockers.append('CREDENTIALS_FERNET_KEY_INVALID')
    return blockers

LINUX_HOST_MODE=os.getenv('BRIDGE_HOST_MODE','').strip().lower()=='linux-host'
HOST_AGENT_URL=os.getenv('HOST_AGENT_URL','http://127.0.0.1:8787/health/ready').strip()
ANALYSIS_CLOCK_SKEW_MS=max(0,int(os.getenv('ANALYSIS_CLOCK_SKEW_SECONDS','120')))*1000
ANALYSIS_QUOTE_MAX_AGE_MS=max(1,int(os.getenv('ANALYSIS_QUOTE_MAX_AGE_SECONDS','15')))*1000
ANALYSIS_TIMEFRAME_POLICY={
    'M1':(60_000,300_000),'M5':(300_000,900_000),'M15':(900_000,2_700_000),
    'M30':(1_800_000,5_400_000),'H1':(3_600_000,10_800_000),
    'H4':(14_400_000,43_200_000),'D1':(86_400_000,172_800_000),
    'W1':(604_800_000,1_209_600_000),
}
ANALYSIS_SYMBOL_POLICY={
    'EUR/USD':('FOREX',5,0.005,0.01),'GBP/USD':('FOREX',5,0.005,0.01),
    'USD/JPY':('FOREX',3,0.5,0.01),'XAU/USD':('METAL',2,5.0,0.02),
    'BTC/USD':('CRYPTO',2,200.0,0.05),
}
ANALYSIS_SESSION_POLICY={'FOREX':True,'METAL':True,'CRYPTO':False}
def analysis_policy_symbol(value):
    raw=str(value or '').strip().upper()
    if raw in ANALYSIS_SYMBOL_POLICY:
        return raw
    key=''.join(ch for ch in raw if ch.isalnum())
    if not key:
        return ''
    for candidate in ANALYSIS_SYMBOL_POLICY:
        canonical=''.join(ch for ch in candidate if ch.isalnum())
        if key==canonical or key.startswith(canonical):
            return candidate
    return ''
_NEWS_CACHE={}
app=FastAPI(title='DestinedFX MT5 Bridge', version='1.0', telemetry={'tracing':False,'metrics':False,'logs':False,'operation_spans':False})
app.include_router(biquote_router)
app.include_router(discovery_router)
BRIDGE_ROLE=os.getenv('BRIDGE_ROLE','SUPPORT' if os.getenv('RENDER_SERVICE_ID','').strip() else 'MAIN').strip().upper()
if BRIDGE_ROLE not in ('MAIN','SUPPORT'):
    raise ValueError('BRIDGE_ROLE must be MAIN or SUPPORT')
# Live is enabled by default on the MAIN bridge (owner correction: live is
# the main course, not blanket-disabled). Set LIVE_EXECUTION_ENABLED=false
# only as an explicit operator kill switch. SUPPORT/Render stays off via
# BRIDGE_ROLE=SUPPORT + its explicit false in render.yaml (discovery only).
# Safety is per-session: exact live sign-in + typed CONFIRM REAL TRADE +
# mode-mismatch refusal, enforced before any live START/order.
LIVE_EXECUTION_CONFIGURED=os.getenv('LIVE_EXECUTION_ENABLED','true').strip().lower()=='true'
MAIN_BRIDGE_LEASE_FILE=os.getenv('MAIN_BRIDGE_LEASE_FILE','').strip()
MAIN_BRIDGE_LEASE_TTL_SECONDS=75
MAIN_REGISTRATION_TTL_SECONDS=75
MAIN_REGISTRATION_FILE=os.getenv('MAIN_REGISTRATION_FILE','/tmp/destinedfx-main-bridge-registration.json')
_MAIN_REGISTRATION_LOCK=threading.RLock()
_MAIN_REGISTRATION_STATE={}
RENDER_SUPPORT_URL=os.getenv('DESTINEDFX_RENDER_SUPPORT_URL','https://destinedfx-managed-bridge.onrender.com').strip().rstrip('/')
LIGHTNING_REGISTRATION_SECRET=os.getenv('LIGHTNING_REGISTRATION_SECRET','').strip()
LIGHTNING_HOST_DOMAINS=('cloudspaces.litng.ai','studios.litng.ai','litng.ai','lightning.ai','trycloudflare.com','ts.net')
DISCOVERY_REGISTRATION_ENABLED=os.getenv('DISCOVERY_REGISTRATION_ENABLED','true').strip().lower() in ('1','true','yes','on')
DISCOVERY_REGISTRATION_INTERVAL_SECONDS=max(10,min(60,int(os.getenv('DISCOVERY_REGISTRATION_INTERVAL_SECONDS','20'))))
_DISCOVERY_TASK=None
_TERMINAL_OFFLINE_TASK=None
_DISCOVERY_LAST={}


def discovery_fernet():
    """Encrypt the host pairing token at rest on the Render directory.

    The same LIGHTNING_REGISTRATION_SECRET is present on the Lightning Bridge
    and the Render Support service, so neither side stores or logs plaintext.
    """
    secret=LIGHTNING_REGISTRATION_SECRET
    if not secret:
        return None
    key=base64.urlsafe_b64encode(hashlib.sha256(('destinedfx-discovery:'+secret).encode('utf-8')).digest())
    return Fernet(key)


def main_bridge_lease_status(now_epoch=None):
    if BRIDGE_ROLE!='MAIN' or not LIVE_EXECUTION_CONFIGURED or not MAIN_BRIDGE_LEASE_FILE:
        return {'active':False,'status':'DISABLED','expires_at':None,'last_heartbeat':None}
    current=time.time() if now_epoch is None else float(now_epoch)
    try:
        raw=json.loads(Path(MAIN_BRIDGE_LEASE_FILE).read_text(encoding='utf-8'))
        expires=float(raw.get('expires_at',0))
        if expires<=current:
            return {'active':False,'status':'EXPIRED','expires_at':expires,'last_heartbeat':raw.get('last_heartbeat')}
        return {'active':True,'status':'ONLINE','expires_at':expires,'last_heartbeat':raw.get('last_heartbeat')}
    except (OSError,ValueError,TypeError,AttributeError):
        return {'active':False,'status':'NOT_REGISTERED','expires_at':None,'last_heartbeat':None}


def live_execution_enabled():
    # The exclusive-host lease is only required when a lease file is
    # configured (Codespaces Main). The destiny/InstaBox MAIN bridge has no
    # lease file; requiring one there would blanket-block live.
    return bool(BRIDGE_ROLE=='MAIN' and LIVE_EXECUTION_CONFIGURED and
                (not MAIN_BRIDGE_LEASE_FILE or main_bridge_lease_status().get('active')))


def require_main_live_execution():
    # Live capability gate only: MAIN role + not explicitly disabled +
    # lease (when configured). Per-session typed CONFIRM REAL TRADE and
    # account-mode matching are enforced separately before START/orders.
    if not live_execution_enabled():
        code='LIVE_EXECUTION_DISABLED' if not LIVE_EXECUTION_CONFIGURED else 'MAIN_BRIDGE_LEASE_REQUIRED'
        raise HTTPException(503,detail={
            'code':code,
            'message':'Live execution is not available on this bridge host; new LIVE entries are blocked',
        })


def validate_codespaces_bridge_url(raw, codespace_name):
    try:
        parsed=urlparse(str(raw or '').strip())
        host=(parsed.hostname or '').lower().rstrip('.')
        name=str(codespace_name or '').strip().lower()
        allowed=re.fullmatch(r'([a-z0-9][a-z0-9-]{0,127})-8000\.(app\.github\.dev|preview\.app\.github\.dev|githubpreview\.dev)',host)
        if (parsed.scheme!='https' or not parsed.netloc or parsed.username or parsed.password
                or parsed.port is not None or parsed.path not in ('','/') or parsed.query or parsed.fragment
                or not allowed or allowed.group(1)!=name):
            return None
        return f'https://{host}'
    except (TypeError,ValueError):
        return None


def validate_lightning_bridge_url(raw):
    try:
        parsed=urlparse(str(raw or '').strip())
        host=(parsed.hostname or '').lower().rstrip('.')
        if (parsed.scheme!='https' or not parsed.netloc or not host or parsed.username or parsed.password
                or parsed.port is not None or parsed.path not in ('','/') or parsed.query or parsed.fragment):
            return None
        for domain in LIGHTNING_HOST_DOMAINS:
            suffix='.'+domain
            if host.endswith(suffix):
                name=host[:-len(suffix)]
                if name and ('.' not in name or domain=='ts.net'):
                    return (f'https://{host}',name)
                return None
        return None
    except (TypeError,ValueError):
        return None

def is_lightning_request(request):
    """True when the request arrived through a Lightning AI public host.

    Lightning pairing tokens are issued by the local host itself, so the app
    token is the owner proof there. Public/Codespaces deployments still require
    a signed management identity for broker credentials.
    """
    try:
        raw=(request.headers.get('x-forwarded-host') or request.headers.get('host') or '')
        host=raw.split(',')[0].strip().lower().split(':')[0].rstrip('.')
        return any(host==domain or host.endswith('.'+domain) for domain in LIGHTNING_HOST_DOMAINS)
    except Exception:
        return False


def _load_main_registration_state():
    try:
        path=Path(MAIN_REGISTRATION_FILE)
        if path.is_symlink() or not path.is_file():
            return {}
        info=path.stat()
        if info.st_size>16384 or (os.name!='nt' and stat.S_IMODE(info.st_mode)&0o077):
            return {}
        value=json.loads(path.read_text(encoding='utf-8'))
        return value if isinstance(value,dict) else {}
    except (OSError,ValueError,TypeError):
        return {}


def _save_main_registration_state(value):
    path=Path(MAIN_REGISTRATION_FILE)
    path.parent.mkdir(parents=True,exist_ok=True)
    if path.parent.is_symlink():
        raise OSError('Registration directory may not be a symlink')
    temporary=path.with_name(path.name+'.tmp')
    flags=os.O_CREAT|os.O_WRONLY|os.O_TRUNC|getattr(os,'O_NOFOLLOW',0)
    fd=os.open(temporary,flags,0o600)
    try:
        if os.name!='nt':
            os.fchmod(fd,0o600)
        with os.fdopen(fd,'w',encoding='utf-8') as stream:
            fd=-1
            json.dump(value,stream,separators=(',',':'),sort_keys=True,allow_nan=False)
            stream.write('\n')
            stream.flush()
            os.fsync(stream.fileno())
    finally:
        if fd>=0:
            os.close(fd)
    os.replace(temporary,path)


def main_registration_snapshot(now_epoch=None):
    current=time.time() if now_epoch is None else float(now_epoch)
    with _MAIN_REGISTRATION_LOCK:
        row=dict(_MAIN_REGISTRATION_STATE) or _load_main_registration_state()
    last_seen=float(row.get('last_seen_epoch',0) or 0)
    online=bool(row and last_seen>0 and current-last_seen<=MAIN_REGISTRATION_TTL_SECONDS)
    return {
        'main_bridge_url':row.get('codespace_url','') if online else '',
        'status':'ONLINE' if online else 'OFFLINE',
        'last_heartbeat':row.get('last_heartbeat','') if row else '',
        'codespace_name':row.get('codespace_name','') if row else '',
        'auto_wake_status':row.get('auto_wake_status','ACTIVE') if online else 'AUTO_WAKE_IN_PROGRESS',
        'message':'Main Bridge ONLINE' if online else 'Main Bridge OFFLINE - Auto-wake in progress',
        'heartbeat_age_seconds':max(0,int(current-last_seen)) if last_seen>0 else None,
        'lease_seconds_remaining':max(0,int(MAIN_REGISTRATION_TTL_SECONDS-(current-last_seen))) if online else 0,
    }


def _verify_main_registration_assertion(assertion):
    if not MANAGEMENT_STEP_UP_PUBLIC_KEY:
        raise HTTPException(503,detail={'code':'MAIN_REGISTRATION_AUTH_UNAVAILABLE','message':'Main Bridge registration verification is not configured'})
    try:
        claims=jwt.decode(
            assertion,MANAGEMENT_STEP_UP_PUBLIC_KEY,algorithms=['EdDSA'],
            audience=MANAGEMENT_STEP_UP_AUDIENCE,issuer=MANAGEMENT_STEP_UP_ISSUER,
            options={'require':['iss','aud','sub','iat','exp','purpose','codespace_name']},
            leeway=10,
        )
    except Exception:
        raise HTTPException(401,detail={'code':'MAIN_REGISTRATION_AUTH_INVALID','message':'Codespaces Main registration assertion is invalid or expired'}) from None
    if (claims.get('sub')!='codespaces-main' or claims.get('purpose')!='codespaces-main-registration'
            or not isinstance(claims.get('codespace_name'),str)):
        raise HTTPException(401,detail={'code':'MAIN_REGISTRATION_AUTH_INVALID','message':'Codespaces Main registration assertion has the wrong purpose'})
    return claims


@app.middleware('http')
async def render_support_execution_guard(request:Request,call_next):
    if BRIDGE_ROLE=='SUPPORT':
        # Render is a stateless discovery relay. Only health, signed Main URL
        # registration and discovery are available; all account, pairing,
        # worker, terminal, balance and trading routes are unavailable here.
        allowed_support_routes={
            ('GET','/health'),
            ('GET','/health/live'),
            ('GET','/health/ready'),
            ('GET','/bridge/discovery'),
            ('GET','/bridge/discovery/registry'),
            ('POST','/bridge/discovery/session'),
            ('POST','/bridge/discovery/claim'),
            ('POST','/bridge/register'),
            ('POST','/bridge/register_lightning'),
        }
        if (request.method.upper(),request.url.path) not in allowed_support_routes:
            return JSONResponse(status_code=403,content={'detail':{
                'code':'SUPPORT_DISCOVERY_ONLY',
                'message':'Render is discovery only. Account login, pairing, saved sessions, balances and trading are handled by Codespaces Main.',
            }})
    try:
        # EA file-bridge commands ack from the claim file (up to ~10s);
        # the generic 5s route timeout turned a filled DEMO TEST order
        # into a 504 with no ack (2026-12-28). Only that route gets 15s.
        _timeout=15.0 if (request.method.upper()=='POST'
                          and request.url.path=='/v1/app/commands') else 5.0
        return await asyncio.wait_for(call_next(request), timeout=_timeout)
    except asyncio.TimeoutError:
        return JSONResponse(status_code=504,content={'ok':False,'error':'ROUTE_TIMEOUT'})


@app.post('/bridge/register')
async def register_main_bridge(request:Request,authorization:str|None=Header(default=None)):
    if BRIDGE_ROLE!='SUPPORT':
        raise HTTPException(409,detail={'code':'DISCOVERY_ENDPOINT_NOT_SUPPORT','message':'Register Codespaces Main with the Render Support service'})
    if not authorization or not authorization.startswith('Bearer '):
        raise HTTPException(401,detail={'code':'MAIN_REGISTRATION_AUTH_REQUIRED','message':'A signed Codespaces Main registration assertion is required'})
    claims=_verify_main_registration_assertion(authorization[7:].strip())
    try:
        payload=await asyncio.wait_for(request.json(),timeout=5.0)
    except asyncio.TimeoutError:
        raise HTTPException(408,detail={'code':'MAIN_REGISTRATION_BODY_TIMEOUT','message':'Codespaces Main registration body timed out'}) from None
    except Exception:
        raise HTTPException(400,detail={'code':'MAIN_REGISTRATION_BODY_INVALID','message':'A JSON registration payload is required'}) from None
    if not isinstance(payload,dict):
        raise HTTPException(400,detail={'code':'MAIN_REGISTRATION_BODY_INVALID','message':'A JSON object is required'})
    name=str(claims.get('codespace_name') or '').strip()
    supplied_name=str(payload.get('codespace_name') or name).strip()
    if supplied_name!=name:
        raise HTTPException(401,detail={'code':'MAIN_REGISTRATION_IDENTITY_MISMATCH','message':'Codespace name does not match the signed registration'})
    if str(payload.get('status','ONLINE')).strip().upper()!='ONLINE':
        raise HTTPException(409,detail={'code':'MAIN_BRIDGE_NOT_ONLINE','message':'Only an online Codespaces Main Bridge may register'})
    heartbeat_ts=payload.get('ts',time.time())
    if isinstance(heartbeat_ts,bool) or not isinstance(heartbeat_ts,(int,float)) or abs(time.time()-float(heartbeat_ts))>90:
        raise HTTPException(422,detail={'code':'MAIN_HEARTBEAT_TIMESTAMP_INVALID','message':'Main Bridge heartbeat timestamp is missing, invalid, or stale'})
    bridge_url=validate_codespaces_bridge_url(payload.get('url') or payload.get('codespace_url'),name)
    if not bridge_url:
        raise HTTPException(422,detail={'code':'MAIN_BRIDGE_URL_INVALID','message':'Codespaces Main must register its verified GitHub forwarded port 8000 URL'})
    try:
        # Async, bounded five-second health verification: never block the
        # Render event loop while checking a forwarded Codespaces endpoint.
        async with httpx.AsyncClient(timeout=httpx.Timeout(5.0,connect=3.0)) as client:
            response=await client.get(
                bridge_url+'/health',
                headers={'Accept':'application/json','X-Tunnel-Skip-AntiPhishing-Page':'true'},
            )
        health_payload=response.json()
        if (response.status_code!=200 or not isinstance(health_payload,dict)
                or health_payload.get('status')!='ok'
                or health_payload.get('bridge_role')!='MAIN'
                or health_payload.get('live_execution_configured') is not True
                or health_payload.get('expected_forwarded_host')!=urlparse(bridge_url).hostname):
            raise ValueError('Main health identity mismatch')
    except Exception:
        raise HTTPException(503,detail={'code':'MAIN_BRIDGE_HEALTH_UNVERIFIED','message':'Codespaces Main did not pass public health and forwarded-host verification within 5 seconds'}) from None
    current=time.time()
    with _MAIN_REGISTRATION_LOCK:
        existing=dict(_MAIN_REGISTRATION_STATE) or _load_main_registration_state()
        existing_age=current-float(existing.get('last_seen_epoch',0) or 0)
        if existing and existing.get('codespace_name')!=name and existing_age<=MAIN_REGISTRATION_TTL_SECONDS:
            raise HTTPException(409,detail={'code':'MAIN_BRIDGE_ALREADY_LEASED','message':'Another Codespaces Main currently owns the execution lease'})
        _MAIN_REGISTRATION_STATE.clear()
        _MAIN_REGISTRATION_STATE.update({
            'codespace_url':bridge_url,'codespace_name':name,'last_seen_epoch':current,
            'last_heartbeat':iso(),'auto_wake_status':str(payload.get('auto_wake_status') or 'ACTIVE')[:48],
        })
        try:
            _save_main_registration_state(_MAIN_REGISTRATION_STATE)
        except OSError:
            _MAIN_REGISTRATION_STATE.clear()
            raise HTTPException(503,detail={'code':'MAIN_REGISTRATION_STORAGE_UNAVAILABLE','message':'Render Support could not safely store the Main Bridge lease'}) from None
    return {'ok':True,'registered':True,'status':'ONLINE','codespace_name':name,'lease_seconds':MAIN_REGISTRATION_TTL_SECONDS,'last_heartbeat':iso()}


@app.get('/bridge/discovery')
async def bridge_discovery():
    if BRIDGE_ROLE=='SUPPORT':
        return main_registration_snapshot()
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(5.0,connect=3.0)) as client:
            response=await client.get(RENDER_SUPPORT_URL+'/bridge/discovery',headers={'Accept':'application/json'})
        response.raise_for_status()
        payload=response.json()
        if not isinstance(payload,dict):
            raise ValueError('invalid discovery response')
        return payload
    except Exception:
        return {'main_bridge_url':'','status':'OFFLINE','last_heartbeat':'','codespace_name':os.getenv('CODESPACE_NAME',''),
                'auto_wake_status':'AUTO_WAKE_IN_PROGRESS','message':'Main Bridge OFFLINE - Auto-wake in progress',
                'heartbeat_age_seconds':None,'lease_seconds_remaining':0}


def discovery_registration_payload():
    """Build the Render directory heartbeat without printing any token."""
    if BRIDGE_ROLE!='MAIN' or not DISCOVERY_REGISTRATION_ENABLED:
        return None
    url=bridge_public_url()
    if not validate_lightning_bridge_url(url):
        return None
    if not LIGHTNING_REGISTRATION_SECRET or PAIRING_VAULT_STATUS!='READY':
        return None
    try:
        info=ensure_auto_pairing(force=False)
        token=str(info.get('pairing_token') or '')
    except Exception:
        return None
    if not token:
        return None
    current={}
    try:
        current=state('Bearer '+token)
    except Exception:
        current={}
    account=current.get('account') if isinstance(current.get('account'),dict) else {}
    broker=str(os.getenv('BROKER') or os.getenv('MT5_BROKER') or '').strip().upper()
    mode=str(os.getenv('MT5_MODE') or os.getenv('MODE') or '').strip().upper()
    login=str(account.get('login') or os.getenv('MT5_LOGIN') or os.getenv('EXPECTED_LOGIN') or '').strip()
    server=str(account.get('server') or os.getenv('MT5_SERVER') or os.getenv('EXPECTED_SERVER') or '').strip()
    if not mode:
        mode=str(account.get('account_mode') or '').strip().upper()
    if not broker:
        broker=str(account.get('broker_brand') or os.getenv('DESTINEDFX_BROKER') or 'DERIV').strip().upper()
    if not login or not server:
        proof=mt5_status_for_health()
        login=login or str(proof.get('login') or '')
        server=server or str(proof.get('server') or '')
        mode=mode or str(proof.get('account_mode') or '').upper()
    connected=bool(current.get('terminal_online') and current.get('terminal_connected'))
    trade_allowed=bool(current.get('trade_allowed'))
    if not connected:
        # EA WebRequest is blocked under Wine; fresh file claim is heartbeat.
        try:
            profile_path=os.getenv('DESTINEDFX_FILE_BRIDGE_PROFILE',os.path.join(HOST_CONTROL_DIR,'ea_file_bridge.json'))
            for profile in file_bridge.load_profiles(profile_path):
                if profile.get('broker')!=broker or profile.get('mode')!=mode:
                    continue
                claim=file_bridge.claim_state(profile)
                if claim.get('connected') and str(claim.get('login'))==login and str(claim.get('server'))==server:
                    connected=True
                    trade_allowed=bool(claim.get('trade_allowed'))
                    break
        except Exception:
            pass
    return {
        'url':url,
        'broker':broker,
        'mode':mode,
        'login':login,
        'server':server,
        'connected':connected,
        'trade_allowed':trade_allowed,
        'heartbeat':iso(),
        'pairing_token':token,
    }


def discovery_register_once():
    global _DISCOVERY_LAST
    payload=discovery_registration_payload()
    if payload is None:
        _DISCOVERY_LAST={'status':'SKIPPED','reason':'DISCOVERY_NOT_READY','at':iso()}
        return _DISCOVERY_LAST
    token=payload.pop('pairing_token')
    payload['pairing_token']=token
    body=json.dumps(payload,separators=(',',':')).encode('utf-8')
    request=urllib.request.Request(
        RENDER_SUPPORT_URL+'/bridge/register_lightning',data=body,method='POST',
        headers={'Content-Type':'application/json','Accept':'application/json',
                 'Authorization':'Bearer '+LIGHTNING_REGISTRATION_SECRET},
    )
    try:
        with urllib.request.urlopen(request,timeout=10) as response:
            raw=response.read(4096).decode('utf-8','replace')
            result=json.loads(raw) if raw else {}
            _DISCOVERY_LAST={
                'status':'ONLINE' if response.status==200 and result.get('registered') is True else 'FAILED',
                'bridge_id':str(result.get('bridge_id') or ''),
                'at':iso(),
            }
    except urllib.error.HTTPError as error:
        _DISCOVERY_LAST={'status':'FAILED','http_status':int(error.code),'at':iso()}
    except Exception as error:
        _DISCOVERY_LAST={'status':'FAILED','reason':type(error).__name__,'at':iso()}
    return _DISCOVERY_LAST


def discovery_registration_health():
    last=dict(_DISCOVERY_LAST)
    if not last:
        return {'status':'NOT_REGISTERED','enabled':DISCOVERY_REGISTRATION_ENABLED}
    return {'enabled':DISCOVERY_REGISTRATION_ENABLED,**last}


async def _discovery_registration_loop():
    while True:
        try:
            await asyncio.to_thread(discovery_register_once)
        except Exception:
            LIFECYCLE_LOG.error('Discovery directory registration failed; retrying')
        await asyncio.sleep(DISCOVERY_REGISTRATION_INTERVAL_SECONDS)


def check_terminal_offline_events():
    """Emit one offline event per stale heartbeat sequence, never a fake tick."""
    if BRIDGE_ROLE!='MAIN' or notifications is None:
        return
    now_epoch=time.time()
    with tx() as c:
        rows=c.execute('SELECT id,heartbeat,heartbeat_seq FROM pairings WHERE heartbeat IS NOT NULL').fetchall()
    for row in rows:
        try:
            beat=json.loads(row['heartbeat'])
            stamp=datetime.fromisoformat(str(beat['timestamp']).replace('Z','+00:00')).timestamp()
        except (TypeError,ValueError,KeyError):
            continue
        if now_epoch-stamp<=STALE or not beat.get('terminal_connected'):
            continue
        with tx(True) as c:
            notifications.enqueue(c,row['id'],'terminal.heartbeat_stale',{
                'status':'HEARTBEAT_STALE','heartbeat_age_seconds':int(now_epoch-stamp),
            },f"terminal:stale:{row['id']}:{row['heartbeat_seq']}")


async def _terminal_offline_loop():
    while True:
        try:
            await asyncio.to_thread(check_terminal_offline_events)
        except Exception:
            LIFECYCLE_LOG.error('Terminal offline notification check failed; retrying')
        await asyncio.sleep(15)


@app.get('/health/main-summary')
def main_health_summary():
    lease=main_bridge_lease_status()
    return {'bridge_role':BRIDGE_ROLE,'live_execution_configured':LIVE_EXECUTION_CONFIGURED,
            'live_execution_enabled':live_execution_enabled(),'main_lease_status':lease['status'],
            'last_heartbeat':lease['last_heartbeat'],'codespace_name':os.getenv('CODESPACE_NAME',''),
            'database':'ok' if Path(DB_PATH).exists() else 'initializing'}

_HOST_LIFECYCLE_TASK=None

# Analyzer data is a short-lived, read-only projection, separate from Bot pairings and commands.
_ANALYZER_FEED_LOCK=threading.Lock()
_ANALYZER_FEED_STATE={
    'heartbeat_at_ms':0,
    'terminal_connected':False,
    'account_identity_sha256':'',
    'symbols':[],
    'broker_quotes':[],
    'broker_candles':[],
}
_ANALYZER_MARKET_SELECTION={'symbol':'','timeframe':'M15'}
_FILE_EA_STATE={}
_FILE_EA_STATE_LOCK=threading.Lock()
_FILE_BRIDGE_TASK=None
_FILE_BRIDGE_PROFILE_PATH=os.getenv('DESTINEDFX_FILE_BRIDGE_PROFILE',os.path.join(HOST_CONTROL_DIR,'ea_file_bridge.json'))
_FILE_CLAIM_LOG={}
_FILE_CLAIM_LOG_LOCK=threading.Lock()

def _file_claim_log(key, line, interval=30):
    now=time.time()
    with _FILE_CLAIM_LOG_LOCK:
        if now-_FILE_CLAIM_LOG.get(key,0) < interval:
            return
        _FILE_CLAIM_LOG[key]=now
    print(line, flush=True)

def _file_bridge_tick():
    profiles=file_bridge.load_profiles(_FILE_BRIDGE_PROFILE_PATH)
    next_state={}
    for profile in profiles:
        state=file_bridge.claim_state(profile)
        next_state[profile['profile']]=state
        if state.get('connected'):
            broker_proof.observe_claim(_broker_proof_path(),state)
            _file_claim_log(
                ('ok',state['login'],state['server'],state['account_mode'],state['broker']),
                f"EA CONNECTED login={state['login']} server={state['server']} "
                f"mode={state['account_mode']} broker={state['broker']} via=file",
                interval=60,
            )
        elif state.get('last_error'):
            _file_claim_log(('fail',state['last_error']), state['last_error'], interval=30)
    with _FILE_EA_STATE_LOCK:
        _FILE_EA_STATE.clear()
        _FILE_EA_STATE.update(next_state)

def _file_state_for_profile(profile):
    with _FILE_EA_STATE_LOCK:
        state=_FILE_EA_STATE.get(profile)
        return dict(state) if state else None

def _file_claim_match(broker,mode,login,server):
    """Fresh validated file claim for exactly this broker/mode/login/server."""
    _file_bridge_tick()
    profile=f"{str(broker).upper()}_{str(mode).upper()}"
    state=_file_state_for_profile(profile)
    if not state or not state.get('connected'): return None,None
    if str(state.get('login'))!=str(login) or str(state.get('server'))!=str(server): return None,None
    prof=next((x for x in file_bridge.load_profiles(_FILE_BRIDGE_PROFILE_PATH) if x['profile']==profile),None)
    if not prof or not prof.get('command_path'): return None,None
    return state,prof

def _host_credential_candidates(broker,mode,login,server):
    """Every host secret file for exactly this broker/mode/login/server.

    A Bridge restart with a different working directory or environment can
    change which secrets root is found first; a stale duplicate in one root
    must not lock out the correct password stored in another. Passwords are
    never logged. Returns [(path, password), ...] in root order."""
    name=f"{str(broker).lower()}-{str(mode).lower()}.ini"
    roots=[os.getenv('MT5_SECRETS_DIR',''),str(Path(DB_PATH).parent/'secrets'),str(Path.cwd()/'.data'/'secrets')]
    candidates=[]; seen=set()
    for root in roots:
        if not root: continue
        path=Path(root)/name
        try:
            resolved=str(path.resolve())
            if resolved in seen: continue
            seen.add(resolved)
            if path.is_symlink() or not path.is_file(): continue
            vals={}
            for line in path.read_text(encoding='utf-8',errors='ignore').splitlines():
                if '=' in line:
                    k,v=line.split('=',1); vals[k.strip().upper()]=v.strip()
            if vals.get('LOGIN')==str(login) and vals.get('SERVER')==str(server) and vals.get('PASSWORD'):
                candidates.append((path,vals['PASSWORD']))
        except OSError:
            continue
    return candidates

def _host_credential_password(broker,mode,login,server):
    candidates=_host_credential_candidates(broker,mode,login,server)
    return candidates[0][1] if candidates else None

def _heal_host_credential_files(candidates,login,server,password):
    """Rewrite stale duplicate secret files to the verified password.

    Only files already bound to this exact login/server are touched, and
    only after the typed password matched a host candidate or the stored
    managed credential. Best effort; never logs the password."""
    for path,stored in candidates:
        if secrets.compare_digest(stored,password): continue
        try:
            if path.is_symlink(): continue
            tmp=path.with_suffix('.ini.tmp')
            tmp.write_text(f"LOGIN={login}\nSERVER={server}\nPASSWORD={password}\n",encoding='utf-8')
            try: tmp.chmod(0o600)
            except OSError: pass
            tmp.replace(path)
        except OSError:
            continue

def _stored_managed_password(pairing_id,brand,mode,login,server,fernet):
    """Previously verified password for this pairing, if identity matches."""
    try:
        with tx() as c:
            row=c.execute(
                'SELECT login_enc,server_enc,password_enc,broker_brand,account_mode,revoked '
                'FROM managed_accounts WHERE pairing_id=?',(pairing_id,)).fetchone()
        if not row or row['revoked']: return None
        if str(row['broker_brand']).upper()!=str(brand).upper(): return None
        if str(row['account_mode']).upper()!=str(mode).upper(): return None
        if fernet.decrypt(str(row['login_enc']).encode()).decode()!=str(login): return None
        if fernet.decrypt(str(row['server_enc']).encode()).decode()!=str(server): return None
        password=fernet.decrypt(str(row['password_enc']).encode()).decode()
        return password or None
    except Exception:
        return None

def _persist_verified_managed_password(pairing_id,brand,mode,login,server,password,fernet):
    """Keep the stored credential current after a verified sign-in.

    The already-active 409 path previously skipped this, so the stored
    password could go stale while phone logins kept succeeding."""
    try:
        with tx(True) as c:
            row=c.execute(
                'SELECT login_enc,server_enc,broker_brand,account_mode,revoked '
                'FROM managed_accounts WHERE pairing_id=?',(pairing_id,)).fetchone()
            if not row or row['revoked']: return
            if str(row['broker_brand']).upper()!=str(brand).upper(): return
            if str(row['account_mode']).upper()!=str(mode).upper(): return
            if fernet.decrypt(str(row['login_enc']).encode()).decode()!=str(login): return
            if fernet.decrypt(str(row['server_enc']).encode()).decode()!=str(server): return
            c.execute('UPDATE managed_accounts SET password_enc=? WHERE pairing_id=?',
                      (fernet.encrypt(password.encode()).decode(),pairing_id))
    except Exception:
        pass

def _file_trade_ready(claim):
    return bool(claim and claim.get('connected') and claim.get('terminal_trade_allowed')
        and claim.get('mql_trade_allowed') and claim.get('account_trade_allowed')
        and claim.get('account_trade_expert'))


def _forex_gate_now():
    return time.time()

def _enforce_forex_gate(*, account, quote, positions, pending, symbol, side,
                        stop_loss, take_profit, risk_percent,
                        requested_volume, daily_pnl, news_minutes):
    """Fail-closed forex_rules gate on every bridge opening order.

    Explicit phone/manual/forward-Execute/DEMO_TEST submission is the
    entry confirmation.  Blocked orders raise 409 with the plain
    explanation (incl. amount-too-small / minimum safe amount); no
    command is written or queued.  Returns the audit summary."""
    decision=forex_gate.gate_opening_order(
        account=account, quote=quote, positions=positions, pending=pending,
        symbol=symbol, side=side, stop_loss=stop_loss,
        take_profit=take_profit, risk_percent=risk_percent,
        requested_volume=requested_volume, daily_pnl=daily_pnl,
        news_minutes_to_event=news_minutes, confirmation=True,
        now_epoch=_forex_gate_now())
    if not decision.allowed:
        raise HTTPException(409,detail={'code':'FOREX_GATE_BLOCKED',
            'reasons':list(decision.reasons),
            'message':decision.explanation,
            'min_safe_amount':decision.min_safe_amount,
            'min_safe_capital':decision.min_safe_capital})
    return forex_gate.gate_summary(decision)

def _news_minutes_from_claim(claim,symbol):
    """Per-symbol EA news evidence; None = missing/unknown (blocks).

    CLEAR means the EA calendar check found no high-impact event
    within +/-15 minutes for this exact symbol; HIGH_IMPACT_WINDOW
    means inside the blackout now."""
    by_symbol=claim.get('news_by_symbol') if isinstance(claim.get('news_by_symbol'),dict) else {}
    status=str(by_symbol.get(symbol,'')).upper()
    if status=='CLEAR':
        return 999.0
    if status=='HIGH_IMPACT_WINDOW':
        return 0.0
    return None

def _broker_proof_path():
    return os.getenv('DESTINEDFX_BROKER_PROOF_PATH','').strip() or str(Path(DB_PATH).parent/'broker_proof.json')

def _ensure_catalogue_seed(reason):
    """Install the bundled merged server catalogue in-app (no upload).

    Best effort: a refused seed never blocks sign-in by itself (an
    already-installed catalogue may serve it), and entries stay
    fail-closed behind the broker proof gate either way."""
    try:
        result=ensure_catalogue_seed()
    except CatalogueSeedError as failure:
        print(f"CATALOGUE_SEED refused reason={reason} code={failure.code}",flush=True)
        return {'installed':False,'reason':failure.code}
    except Exception:
        print(f"CATALOGUE_SEED failed reason={reason}",flush=True)
        return {'installed':False,'reason':'CATALOGUE_SEED_FAILED'}
    if result.get('installed') or result.get('reason') not in ('ALREADY_INSTALLED','TERMINAL_TEMPLATE_NOT_CONFIGURED'):
        print(f"CATALOGUE_SEED reason={reason} result={result.get('reason')} "
              f"size={result.get('size')} sha256_prefix={result.get('sha256_prefix')} "
              f"backups={result.get('backups')}",flush=True)
    return result

def _require_broker_proven(broker,mode,login,server,claim=None):
    """Entry proof gate: execution START + opening orders fail closed
    with BROKER_NOT_PROVEN until the exact broker/mode is proven
    (static terminal-proven demo, or a persisted dynamic proof from a
    connected identity-matched claim with balance>0 and 17/17 symbols).
    Scan-only START never reaches here; LIVE still needs its typed
    CONFIRM REAL TRADE lease separately."""
    status=broker_proof.proof_status(_broker_proof_path(),broker,mode,login,server,claim=claim)
    if not status['proven']:
        raise HTTPException(409,detail={'code':'BROKER_NOT_PROVEN',
            'message':(f"Entries are blocked for {str(broker).upper()} {str(mode).upper()} until this exact "
                       "account is proven connected with balance and all 17 symbols resolved. "
                       "Scan-only START is allowed; no order was sent.")})
    return status

def _heartbeat_proof_claim(managed, beat):
    account=(beat or {}).get('account') or {}
    return {'connected':bool((beat or {}).get('terminal_connected')),
            'broker':managed['broker_brand'],'account_mode':managed['account_mode'],
            'login':account.get('login'),'server':account.get('server'),
            'balance':account.get('balance'),'scanner':(beat or {}).get('scanner') or {}}

async def _file_bridge_guard():
    while True:
        try:
            await asyncio.to_thread(_file_bridge_tick)
        except Exception:
            pass
        await asyncio.sleep(1)

async def _host_lifecycle_guard():
    """Queue an idempotent safety stop before an EPHEMERAL host reaches its hard limit."""
    while True:
        try:
            queued=await asyncio.wait_for(asyncio.to_thread(queue_host_expiry_safety_stops),timeout=5.0)
            if queued:
                LIFECYCLE_LOG.warning("Host-expiry safety stop queued for %s managed pairing(s)",queued)
        except Exception:
            # Never log job payloads, broker identity, or credentials. Retry on the next tick.
            LIFECYCLE_LOG.error("Host-expiry safety stop scheduling failed; retrying")
        await asyncio.sleep(5)

@app.on_event('startup')
async def _start_host_lifecycle_guard():
    global _HOST_LIFECYCLE_TASK, _FILE_BRIDGE_TASK, _DISCOVERY_TASK, _TERMINAL_OFFLINE_TASK
    await asyncio.to_thread(_ensure_catalogue_seed,'startup')
    if _FILE_BRIDGE_TASK is None:
        _FILE_BRIDGE_TASK=asyncio.create_task(_file_bridge_guard())
    if BRIDGE_ROLE!='MAIN':
        return
    try:
        auto_pair_on_boot()
    except Exception:
        # Never expose or log the vault key, generated credentials, or database row contents.
        LIFECYCLE_LOG.error('Automatic pairing vault initialization failed; auto-pairing is disabled')
    if DISCOVERY_REGISTRATION_ENABLED and _DISCOVERY_TASK is None:
        _DISCOVERY_TASK=asyncio.create_task(_discovery_registration_loop())
    if _TERMINAL_OFFLINE_TASK is None:
        _TERMINAL_OFFLINE_TASK=asyncio.create_task(_terminal_offline_loop())
    if HOST_PROFILE == 'EPHEMERAL' and HOST_STARTED_AT_EPOCH_SECONDS > 0 and _HOST_LIFECYCLE_TASK is None:
        _HOST_LIFECYCLE_TASK=asyncio.create_task(_host_lifecycle_guard())

@app.on_event('shutdown')
async def _stop_host_lifecycle_guard():
    global _HOST_LIFECYCLE_TASK, _FILE_BRIDGE_TASK, _DISCOVERY_TASK, _TERMINAL_OFFLINE_TASK
    task=_HOST_LIFECYCLE_TASK
    _HOST_LIFECYCLE_TASK=None
    if task is not None:
        task.cancel()
        try:
            await task
        except asyncio.CancelledError:
            pass
    discovery_task=_DISCOVERY_TASK
    _DISCOVERY_TASK=None
    if discovery_task is not None:
        discovery_task.cancel()
        try:
            await discovery_task
        except asyncio.CancelledError:
            pass
    offline_task=_TERMINAL_OFFLINE_TASK
    _TERMINAL_OFFLINE_TASK=None
    if offline_task is not None:
        offline_task.cancel()
        try:
            await offline_task
        except asyncio.CancelledError:
            pass
    file_task=_FILE_BRIDGE_TASK
    _FILE_BRIDGE_TASK=None
    if file_task is not None:
        file_task.cancel()
        try:
            await file_task
        except asyncio.CancelledError:
            pass

def cloudflare_access_settings():
    team_domain=os.getenv('CF_ACCESS_TEAM_DOMAIN','').strip().rstrip('/')
    audience=os.getenv('CF_ACCESS_AUD','').strip()
    if not team_domain and not audience: return None
    parsed=urlparse(team_domain)
    host=(parsed.hostname or '').lower().rstrip('.')
    if (parsed.scheme!='https' or parsed.port is not None or parsed.path or parsed.query or parsed.fragment or parsed.username or parsed.password or
        not re.fullmatch(r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.cloudflareaccess\.com',host) or
        not audience or len(audience)>2048):
        raise ValueError('Cloudflare Access origin validation is incompletely or incorrectly configured')
    return team_domain,audience

@lru_cache(maxsize=4)
def _cloudflare_jwks_client(team_domain):
    return PyJWKClient(team_domain+'/cdn-cgi/access/certs',cache_jwk_set=True,lifespan=300,timeout=5)

def validate_cloudflare_assertion(assertion):
    settings=cloudflare_access_settings()
    if settings is None: return False
    team_domain,audience=settings
    signing_key=_cloudflare_jwks_client(team_domain).get_signing_key_from_jwt(assertion)
    claims=jwt.decode(assertion,signing_key.key,algorithms=['RS256'],audience=audience,issuer=team_domain,
        options={'require':['exp','iat','iss','aud']},leeway=30)
    return isinstance(claims,dict)

def now(): return datetime.now(timezone.utc)
def iso(dt=None): return (dt or now()).isoformat().replace('+00:00','Z')
def digest(s): return hashlib.sha256(s.encode()).hexdigest()
def linux_host_report():
    if not LINUX_HOST_MODE: return {'healthy': True, 'mode': 'windows-or-managed-host'}
    try:
        try:
            with urllib.request.urlopen(HOST_AGENT_URL, timeout=2) as response:
                payload=json.loads(response.read(128000).decode('utf-8'))
        except urllib.error.HTTPError as response:
            payload=json.loads(response.read(128000).decode('utf-8'))
        if not isinstance(payload,dict): raise ValueError('host-agent response is not an object')
    except Exception as exc:
        raise HTTPException(503, detail={'code':'LINUX_HOST_AGENT_UNHEALTHY','message':'Linux host agent is unavailable or reports blocked readiness'}) from exc
    if payload.get('wine_ok') is False:
        raise HTTPException(503, detail={'code':'WINE_VERSION_UNSUPPORTED','message':'Host Wine version is unsupported; run the guard fix'})
    if not payload.get('healthy'):
        raise HTTPException(503, detail={'code':'LINUX_HOST_AGENT_UNHEALTHY','message':'Linux host agent is unavailable or reports blocked readiness'})
    isolation=payload.get('slot_isolation') or {}
    if LINUX_HOST_MODE and (not isolation.get('enabled') or not isolation.get('ready')):
        raise HTTPException(503,detail={'code':'PER_USER_TERMINAL_ISOLATION_REQUIRED','message':'The root host agent has not verified the isolated per-pairing MT5 slot runtime'})
    return payload


def linux_slot_isolation(host):
    """Return slot isolation evidence, defaulting to unverified when no host report exists."""
    if not isinstance(host, dict):
        return {}
    isolation = host.get('slot_isolation')
    return isolation if isinstance(isolation, dict) else {}


def require_live_host_isolation(minimum_active_slots=1):
    """Require one root-attested isolated slot for the exact authenticated LIVE terminal.

    Persistence duration, backup health and a second DEMO account are not LIVE
    authorization criteria. Per-user process isolation remains in place so one
    broker account cannot read another user's credentials or terminal process.
    """
    if LINUX_HOST_MODE:
        host = linux_host_report()
        isolation = linux_slot_isolation(host)
        active = isolation.get('active_slots')
        maximum = isolation.get('max_slots')
        valid_active = isinstance(active, int) and not isinstance(active, bool)
        valid_maximum = isinstance(maximum, int) and not isinstance(maximum, bool)
        if isolation.get('enabled') is not True or isolation.get('ready') is not True:
            raise HTTPException(503, detail={
                'code': 'PER_USER_TERMINAL_ISOLATION_REQUIRED',
                'message': 'The root host agent has not verified the isolated per-pairing MT5 terminal',
            })
        if not valid_maximum or maximum < 1 or not valid_active or active < 1:
            raise HTTPException(409, detail={
                'code': 'LIVE_TERMINAL_SLOT_NOT_READY',
                'message': 'One root-attested isolated LIVE MT5 terminal slot must be active',
                'active_slots': active if valid_active else 0,
                'max_slots': maximum if valid_maximum else 0,
            })
        return isolation
    if not _isolation_evidence_verified():
        raise HTTPException(409, detail={
            'code': 'PER_USER_TERMINAL_ISOLATION_REQUIRED',
            'message': 'This worker has not proved separate per-user process identities and account ACLs',
        })
    return {}


def host_agent_shared_token():
    """Read the root-agent secret from a systemd credential, with env fallback for test/dev hosts."""
    secret=os.getenv('HOST_AGENT_TOKEN','').strip()
    if secret:
        return secret
    credential_path=os.getenv('HOST_AGENT_TOKEN_FILE','').strip()
    if not credential_path:
        return ''
    try:
        path=Path(credential_path)
        info=path.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_nlink!=1
                or stat.S_IMODE(info.st_mode)&0o077
                or info.st_uid not in (0,os.geteuid())):
            return ''
        return path.read_text(encoding='utf-8').strip()
    except (OSError,UnicodeError):
        return ''


def host_agent_slot_request(path, payload):
    """Request root-only validation of a reserved or running per-user MT5 slot."""
    if not LINUX_HOST_MODE or not path.startswith('/internal/slot/'):
        raise HTTPException(503,detail={'code':'SLOT_ATTESTATION_UNAVAILABLE','message':'Isolated slot verification is unavailable'})
    secret=host_agent_shared_token()
    parsed=urlparse(HOST_AGENT_URL)
    health_path=parsed.path.rstrip('/')
    if health_path.endswith('/health/ready'):
        health_path=health_path[:-len('/health/ready')]
    if (len(secret)<32 or parsed.scheme!='http' or parsed.hostname not in LOOPBACK_HOSTS
            or parsed.username or parsed.password or parsed.query or parsed.fragment
            or health_path not in ('','/')):
        raise HTTPException(503,detail={'code':'SLOT_ATTESTATION_UNAVAILABLE','message':'Root host-agent authentication is not configured'})
    # HOST_AGENT_URL is the readiness URL used by linux_host_report(); internal
    # slot checks must target the same loopback agent origin, not append to /health/ready.
    agent_origin=f'{parsed.scheme}://{parsed.netloc}'
    raw=json.dumps(payload,separators=(',',':'),allow_nan=False).encode('utf-8')
    req=urllib.request.Request(f'{agent_origin}{path}',data=raw,headers={
        'Authorization':'Bearer '+secret,'Content-Type':'application/json','Accept':'application/json'
    },method='POST')
    try:
        with urllib.request.urlopen(req,timeout=4) as response:
            result=json.loads(response.read(32768).decode('utf-8'))
    except urllib.error.HTTPError as error:
        try: detail=json.loads(error.read(4096).decode('utf-8'))
        except Exception: detail={}
        code=detail.get('code','SLOT_AGENT_REJECTED') if isinstance(detail,dict) else 'SLOT_AGENT_REJECTED'
        raise HTTPException(409,detail={'code':code,'message':'Root host agent rejected isolated MT5 process evidence'}) from None
    except Exception:
        raise HTTPException(503,detail={'code':'SLOT_AGENT_UNAVAILABLE','message':'Root host agent could not verify the isolated MT5 process'}) from None
    if not isinstance(result,dict) or result.get('verified') is not True:
        raise HTTPException(409,detail={'code':'SLOT_AGENT_REJECTED','message':'Root host agent did not verify the isolated MT5 process'})
    return result


def _slot_process_payload(row, pid=None, start_ticks=None):
    return {
        'pairing_id':row['pairing_id'],'job_id':row['job_id'],
        'linux_user':row['linux_user'],'linux_uid':row['linux_uid'],
        'slot_root':row['slot_root'],'terminal_home':row['terminal_home'],
        'wine_prefix':row['wine_prefix'],'terminal_path':row['terminal_path'],
        'xauthority':row['xauthority'],'display':row['display'],
        'xvfb_pid':row['xvfb_pid'],'xvfb_start_ticks':row['xvfb_start_ticks'],
        'pid':pid if pid is not None else row['process_pid'],
        'start_ticks':start_ticks if start_ticks is not None else row['process_start_ticks'],
    }


def verify_linux_job_process(row, pid=None, start_ticks=None):
    if not LINUX_HOST_MODE:
        return True
    required=('job_id','linux_user','slot_root','terminal_home','wine_prefix','terminal_path',
              'xauthority','display','xvfb_pid','xvfb_start_ticks')
    if any(not row[key] for key in required) or (pid is None and not row['process_pid']) or (start_ticks is None and not row['process_start_ticks']):
        raise HTTPException(409,detail={'code':'LINUX_SLOT_EVIDENCE_INCOMPLETE','message':'Finalized per-user MT5 process evidence is incomplete'})
    host_agent_slot_request('/internal/slot/process',_slot_process_payload(row,pid,start_ticks))
    return True
def _broker_brand_valid(brand):
    key = str(brand or '').strip().upper()
    return bool(
        key and key != 'UNKNOWN' and 2 <= len(key) <= 40
        and re.fullmatch(r'[A-Z0-9][A-Z0-9 .&_-]{1,39}', key)
    )


def broker_company_matches(brand, company):
    """Bind an MT5 profile to the broker identity actually reported by its terminal."""
    key = str(brand or '').strip().upper()
    if not _broker_brand_valid(key):
        return False
    normalized_brand = ''.join(ch for ch in key if ch.isalnum())
    normalized_company = ''.join(ch for ch in str(company or '').upper() if ch.isalnum())
    return bool(normalized_brand and normalized_company and normalized_brand in normalized_company)


def broker_server_matches(brand, expected_server, actual_server):
    """Require the authenticated terminal to use the exact server pinned for this broker profile."""
    expected = str(expected_server or '').strip()
    actual = str(actual_server or '').strip()
    return _broker_brand_valid(brand) and bool(expected) and hmac.compare_digest(expected, actual)

def token(): return secrets.token_urlsafe(32)
def db():
    os.makedirs(os.path.dirname(os.path.abspath(DB_PATH)),exist_ok=True)
    c=sqlite3.connect(DB_PATH, timeout=10, isolation_level=None)
    c.row_factory=sqlite3.Row
    c.execute('PRAGMA journal_mode=WAL'); c.execute('PRAGMA foreign_keys=ON'); c.execute('PRAGMA busy_timeout=10000')
    c.executescript('''        CREATE TABLE IF NOT EXISTS pairings(id TEXT PRIMARY KEY, code_hash TEXT NOT NULL, app_hash TEXT NOT NULL, terminal_hash TEXT, expires REAL NOT NULL, consumed INTEGER NOT NULL DEFAULT 0, terminal_id TEXT, instance_id TEXT, account TEXT, heartbeat TEXT, created REAL NOT NULL, live_authorized_until REAL, live_authorized_login TEXT, live_authorized_server TEXT, heartbeat_seq INTEGER NOT NULL DEFAULT 0, owner_subject TEXT, owner_tenant TEXT, revocation_pending INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS auto_pairings(
        owner_subject TEXT NOT NULL, owner_tenant TEXT NOT NULL,
        device_id TEXT NOT NULL, profile_key TEXT NOT NULL,
        pairing_id TEXT NOT NULL UNIQUE REFERENCES pairings(id) ON DELETE CASCADE,
        app_token_enc TEXT NOT NULL, pairing_code_enc TEXT NOT NULL,
        created REAL NOT NULL, updated REAL NOT NULL,
        PRIMARY KEY(owner_subject,owner_tenant,device_id,profile_key)
    );
    CREATE TABLE IF NOT EXISTS commands(id INTEGER PRIMARY KEY AUTOINCREMENT, pairing_id TEXT NOT NULL REFERENCES pairings(id), request_id TEXT NOT NULL, action TEXT NOT NULL, config TEXT NOT NULL, ack TEXT, expires_at REAL, request_config TEXT, host_generation TEXT, UNIQUE(pairing_id,request_id));
    CREATE TABLE IF NOT EXISTS host_control(key TEXT PRIMARY KEY, value TEXT NOT NULL, updated REAL NOT NULL);
    CREATE TABLE IF NOT EXISTS close_all_confirmations(token_hash TEXT PRIMARY KEY, pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE, account_mode TEXT NOT NULL, login TEXT NOT NULL, server TEXT NOT NULL, expires_at REAL NOT NULL, used INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS command_items(command_id INTEGER NOT NULL REFERENCES commands(id) ON DELETE CASCADE, ticket TEXT NOT NULL, target_id TEXT NOT NULL, target_kind TEXT NOT NULL, target_volume REAL NOT NULL DEFAULT 0.0, remaining_volume REAL, ack_status TEXT, message TEXT NOT NULL DEFAULT '', operational_status TEXT NOT NULL DEFAULT 'PENDING', ack_heartbeat_seq INTEGER, PRIMARY KEY(command_id,ticket));
    CREATE TABLE IF NOT EXISTS rate(ip TEXT PRIMARY KEY, window REAL NOT NULL, count INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS request_rate(token_hash TEXT PRIMARY KEY, window INTEGER NOT NULL, count INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS managed_accounts(pairing_id TEXT PRIMARY KEY REFERENCES pairings(id) ON DELETE CASCADE, login_enc TEXT NOT NULL, server_enc TEXT NOT NULL, password_enc TEXT NOT NULL, access_type TEXT NOT NULL, revoked INTEGER NOT NULL DEFAULT 0, account_mode TEXT NOT NULL DEFAULT 'UNVERIFIED', broker_brand TEXT NOT NULL DEFAULT 'UNKNOWN', credential_generation TEXT NOT NULL DEFAULT '');
    CREATE TABLE IF NOT EXISTS worker_identities(worker_id TEXT PRIMARY KEY, token_hash TEXT NOT NULL UNIQUE, status TEXT NOT NULL DEFAULT 'ACTIVE', created REAL NOT NULL, expires_at REAL NOT NULL, last_seen REAL, generation INTEGER NOT NULL DEFAULT 1);
    CREATE TABLE IF NOT EXISTS worker_jobs(id TEXT PRIMARY KEY, pairing_id TEXT NOT NULL REFERENCES pairings(id), kind TEXT NOT NULL DEFAULT 'PROVISION', status TEXT NOT NULL, worker_id TEXT, lease_until REAL, lease_started REAL, stale_since REAL, recovery_deadline REAL, error_code TEXT, error_message TEXT, created REAL NOT NULL, requested_account_mode TEXT);
    CREATE TABLE IF NOT EXISTS worker_attestations(id TEXT PRIMARY KEY, pairing_id TEXT NOT NULL REFERENCES pairings(id), worker_id TEXT NOT NULL, slot_id TEXT NOT NULL, linux_uid INTEGER NOT NULL, wine_prefix TEXT NOT NULL, terminal_path TEXT NOT NULL, process_identity TEXT NOT NULL, ea_identity TEXT NOT NULL, broker_brand TEXT NOT NULL, login TEXT NOT NULL, server TEXT NOT NULL, account_mode TEXT NOT NULL, host_generation TEXT NOT NULL, issued_at REAL NOT NULL, expires_at REAL NOT NULL, nonce TEXT NOT NULL UNIQUE, signature TEXT NOT NULL, used INTEGER NOT NULL DEFAULT 0, finalized INTEGER NOT NULL DEFAULT 0, job_id TEXT REFERENCES worker_jobs(id) ON DELETE SET NULL, linux_user TEXT, slot_root TEXT, terminal_home TEXT, xauthority TEXT, display TEXT, xvfb_pid INTEGER, xvfb_start_ticks INTEGER, process_pid INTEGER, process_start_ticks INTEGER);
    CREATE TABLE IF NOT EXISTS trade_ledger(pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE, identity TEXT NOT NULL, account_mode TEXT NOT NULL, position_id TEXT, order_ticket TEXT, deal_ticket TEXT, symbol TEXT NOT NULL, direction TEXT, status TEXT NOT NULL, payload TEXT NOT NULL, first_seen REAL NOT NULL, updated REAL NOT NULL, PRIMARY KEY(pairing_id,identity));
    CREATE TABLE IF NOT EXISTS trade_ledger_events(id INTEGER PRIMARY KEY AUTOINCREMENT, pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE, identity TEXT NOT NULL, account_mode TEXT NOT NULL, position_id TEXT, order_ticket TEXT, deal_ticket TEXT, symbol TEXT NOT NULL, direction TEXT, status TEXT NOT NULL, payload TEXT NOT NULL, signature TEXT NOT NULL, created REAL NOT NULL);
    CREATE INDEX IF NOT EXISTS idx_trade_ledger_events_pair_cursor ON trade_ledger_events(pairing_id,id);
    CREATE TABLE IF NOT EXISTS analysis_requests(pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE, request_id TEXT NOT NULL, payload_hash TEXT NOT NULL, response TEXT NOT NULL, created REAL NOT NULL, PRIMARY KEY(pairing_id,request_id));
    CREATE TABLE IF NOT EXISTS ip_guard(ip TEXT PRIMARY KEY, window REAL NOT NULL, count INTEGER NOT NULL, fails INTEGER NOT NULL, fail_window REAL NOT NULL, locked_until REAL NOT NULL);
    CREATE TABLE IF NOT EXISTS owner_bootstrap(code_hash TEXT PRIMARY KEY, expires REAL NOT NULL, used INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS broker_servers(id TEXT PRIMARY KEY, pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE, broker_brand TEXT NOT NULL, server TEXT NOT NULL, company TEXT NOT NULL DEFAULT '', account_mode TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, source TEXT NOT NULL DEFAULT 'MANUAL', created REAL NOT NULL, updated REAL NOT NULL, UNIQUE(pairing_id,broker_brand,server,account_mode));
    CREATE TABLE IF NOT EXISTS broker_server_events(id INTEGER PRIMARY KEY AUTOINCREMENT, pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE, server_id TEXT, action TEXT NOT NULL, payload TEXT NOT NULL, created REAL NOT NULL);
    CREATE TABLE IF NOT EXISTS saved_accounts(id TEXT PRIMARY KEY, pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE, login_enc TEXT NOT NULL, server_enc TEXT NOT NULL, password_enc TEXT NOT NULL, broker_brand TEXT NOT NULL, account_mode TEXT NOT NULL, nickname TEXT NOT NULL DEFAULT '', active INTEGER NOT NULL DEFAULT 0, revoked INTEGER NOT NULL DEFAULT 0, created REAL NOT NULL, updated REAL NOT NULL);
    CREATE TABLE IF NOT EXISTS demo_acceptances(
        id TEXT PRIMARY KEY, pairing_id TEXT NOT NULL UNIQUE REFERENCES pairings(id) ON DELETE CASCADE,
        broker_brand TEXT NOT NULL, login TEXT NOT NULL, server TEXT NOT NULL, company TEXT NOT NULL,
        currency TEXT NOT NULL, account_mode TEXT NOT NULL, heartbeat_seq INTEGER NOT NULL,
        evidence_digest TEXT NOT NULL, accepted_at REAL NOT NULL, expires_at REAL NOT NULL,
        credential_generation TEXT NOT NULL DEFAULT '', worker_id TEXT NOT NULL DEFAULT '',
        worker_generation INTEGER NOT NULL DEFAULT 0, host_generation TEXT NOT NULL DEFAULT '',
        pass_evidence_digest TEXT NOT NULL DEFAULT '', revoked INTEGER NOT NULL DEFAULT 0
    );
    CREATE TABLE IF NOT EXISTS demo_soak_daily(
        pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE,
        day_utc TEXT NOT NULL, first_seen REAL NOT NULL, last_seen REAL NOT NULL,
        heartbeat_count INTEGER NOT NULL DEFAULT 0, risk_clear_count INTEGER NOT NULL DEFAULT 0,
        news_clear_count INTEGER NOT NULL DEFAULT 0, reconciliation_count INTEGER NOT NULL DEFAULT 0,
        ea_instance_ids TEXT NOT NULL DEFAULT '[]', account_digest TEXT NOT NULL,
        credential_generation TEXT NOT NULL, worker_id TEXT NOT NULL, worker_generation INTEGER NOT NULL,
        host_generation TEXT NOT NULL, invalid INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(pairing_id,day_utc)
    );
    CREATE INDEX IF NOT EXISTS idx_demo_soak_pair_day ON demo_soak_daily(pairing_id,day_utc);
    CREATE TABLE IF NOT EXISTS live_challenges(
        id TEXT PRIMARY KEY, pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE,
        challenge_hash TEXT NOT NULL UNIQUE, demo_acceptance_id TEXT NOT NULL REFERENCES demo_acceptances(id),
        demo_pairing_id TEXT, broker_brand TEXT NOT NULL, login TEXT NOT NULL, server TEXT NOT NULL, company TEXT NOT NULL,
        worker_id TEXT NOT NULL, worker_generation INTEGER NOT NULL, host_generation TEXT NOT NULL, credential_generation TEXT NOT NULL DEFAULT '',
        expires_at REAL NOT NULL, used INTEGER NOT NULL DEFAULT 0, created_at REAL NOT NULL
    );
    CREATE TABLE IF NOT EXISTS live_session_challenges(
        id TEXT PRIMARY KEY, pairing_id TEXT NOT NULL REFERENCES pairings(id) ON DELETE CASCADE,
        challenge_hash TEXT NOT NULL UNIQUE, broker_brand TEXT NOT NULL, login TEXT NOT NULL, server TEXT NOT NULL,
        company TEXT NOT NULL, worker_id TEXT NOT NULL, worker_generation INTEGER NOT NULL,
        host_generation TEXT NOT NULL, credential_generation TEXT NOT NULL DEFAULT '',
        expires_at REAL NOT NULL, used INTEGER NOT NULL DEFAULT 0, created_at REAL NOT NULL
    );''')
    c.execute('''CREATE TABLE IF NOT EXISTS live_profile_links(
        pairing_id TEXT PRIMARY KEY REFERENCES pairings(id) ON DELETE CASCADE,
        demo_acceptance_id TEXT NOT NULL REFERENCES demo_acceptances(id),
        demo_pairing_id TEXT,
        broker_brand TEXT NOT NULL, login TEXT NOT NULL, server TEXT NOT NULL,
        credential_generation TEXT NOT NULL, created_at REAL NOT NULL, revoked INTEGER NOT NULL DEFAULT 0
    )''')
    c.execute('CREATE INDEX IF NOT EXISTS idx_pairings_app_hash ON pairings(app_hash)')
    c.execute('CREATE INDEX IF NOT EXISTS idx_pairings_terminal_hash ON pairings(terminal_hash)')
    pairing_columns={r['name'] for r in c.execute('PRAGMA table_info(pairings)').fetchall()}
    for name, definition in (('live_authorized_until','REAL'),('live_authorized_login','TEXT'),('live_authorized_server','TEXT'),('heartbeat_seq','INTEGER NOT NULL DEFAULT 0'),('revocation_pending','INTEGER NOT NULL DEFAULT 0')):
        if name not in pairing_columns: c.execute(f'ALTER TABLE pairings ADD COLUMN {name} {definition}')
    if 'owner_subject' not in pairing_columns: c.execute("ALTER TABLE pairings ADD COLUMN owner_subject TEXT")
    if 'owner_tenant' not in pairing_columns: c.execute("ALTER TABLE pairings ADD COLUMN owner_tenant TEXT")
    managed_columns={r['name'] for r in c.execute('PRAGMA table_info(managed_accounts)').fetchall()}
    if 'credential_generation' not in managed_columns: c.execute("ALTER TABLE managed_accounts ADD COLUMN credential_generation TEXT NOT NULL DEFAULT ''")
    demo_columns={r['name'] for r in c.execute('PRAGMA table_info(demo_acceptances)').fetchall()}
    for name, definition in (
        ('credential_generation',"TEXT NOT NULL DEFAULT ''"),
        ('worker_id',"TEXT NOT NULL DEFAULT ''"),
        ('worker_generation','INTEGER NOT NULL DEFAULT 0'),
        ('host_generation',"TEXT NOT NULL DEFAULT ''"),
        ('pass_evidence_digest',"TEXT NOT NULL DEFAULT ''"),
    ):
        if name not in demo_columns: c.execute(f'ALTER TABLE demo_acceptances ADD COLUMN {name} {definition}')
    challenge_columns={r['name'] for r in c.execute('PRAGMA table_info(live_challenges)').fetchall()}
    for name, definition in (('credential_generation',"TEXT NOT NULL DEFAULT ''"),('demo_pairing_id','TEXT')):
        if name not in challenge_columns: c.execute(f'ALTER TABLE live_challenges ADD COLUMN {name} {definition}')
    link_columns={r['name'] for r in c.execute('PRAGMA table_info(live_profile_links)').fetchall()}
    if 'demo_pairing_id' not in link_columns: c.execute('ALTER TABLE live_profile_links ADD COLUMN demo_pairing_id TEXT')
    command_columns={r['name'] for r in c.execute('PRAGMA table_info(commands)').fetchall()}
    for name, definition in (('expires_at','REAL'),('request_config','TEXT'),('host_generation','TEXT')):
        if name not in command_columns: c.execute(f'ALTER TABLE commands ADD COLUMN {name} {definition}')
    item_columns={r['name'] for r in c.execute('PRAGMA table_info(command_items)').fetchall()}
    for name, definition in (('target_volume','REAL NOT NULL DEFAULT 0.0'),('remaining_volume','REAL')):
        if name not in item_columns: c.execute(f'ALTER TABLE command_items ADD COLUMN {name} {definition}')
    managed_columns={r['name'] for r in c.execute('PRAGMA table_info(managed_accounts)').fetchall()}
    if 'account_mode' not in managed_columns: c.execute("ALTER TABLE managed_accounts ADD COLUMN account_mode TEXT NOT NULL DEFAULT 'UNVERIFIED'")
    if 'broker_brand' not in managed_columns: c.execute("ALTER TABLE managed_accounts ADD COLUMN broker_brand TEXT NOT NULL DEFAULT 'UNKNOWN'")
    for name, definition in (('cost_model',"TEXT NOT NULL DEFAULT 'OBSERVED_ROUND_TURN'"),('commission_per_lot','REAL NOT NULL DEFAULT 0.0'),('cost_evidence',"TEXT NOT NULL DEFAULT ''")):
        if name not in managed_columns: c.execute(f'ALTER TABLE managed_accounts ADD COLUMN {name} {definition}')
    job_columns={r['name'] for r in c.execute('PRAGMA table_info(worker_jobs)').fetchall()}
    if 'lease_started' not in job_columns: c.execute('ALTER TABLE worker_jobs ADD COLUMN lease_started REAL')
    if 'stale_since' not in job_columns: c.execute('ALTER TABLE worker_jobs ADD COLUMN stale_since REAL')
    if 'recovery_deadline' not in job_columns: c.execute('ALTER TABLE worker_jobs ADD COLUMN recovery_deadline REAL')
    if 'requested_account_mode' not in job_columns: c.execute("ALTER TABLE worker_jobs ADD COLUMN requested_account_mode TEXT")
    attestation_columns={r['name'] for r in c.execute('PRAGMA table_info(worker_attestations)').fetchall()}
    for name,definition in (
        ('finalized','INTEGER NOT NULL DEFAULT 0'),('linux_user','TEXT'),('slot_root','TEXT'),
        ('terminal_home','TEXT'),('xauthority','TEXT'),('display','TEXT'),('xvfb_pid','INTEGER'),
        ('xvfb_start_ticks','INTEGER'),('process_pid','INTEGER'),('process_start_ticks','INTEGER'),
    ):
        if name not in attestation_columns: c.execute(f'ALTER TABLE worker_attestations ADD COLUMN {name} {definition}')
    return c
@contextmanager
def tx(immediate=False):
    c=db(); c.execute('BEGIN IMMEDIATE' if immediate else 'BEGIN')
    try: yield c; c.commit()
    except: c.rollback(); raise
    finally: c.close()

def _write_private_text(path,text):
    directory=os.path.dirname(os.path.abspath(path))
    os.makedirs(directory,exist_ok=True)
    try:
        os.chmod(directory,0o700)
    except OSError:
        pass
    temporary=path+'.tmp'
    fd=os.open(temporary,os.O_WRONLY|os.O_CREAT|os.O_TRUNC|getattr(os,'O_NOFOLLOW',0),0o600)
    with os.fdopen(fd,'w',encoding='utf-8') as stream:
        stream.write(text)
    os.replace(temporary,path)

def _read_pairing_state():
    try:
        with open(PAIRING_STATE_FILE,'r',encoding='utf-8') as stream:
            data=json.load(stream)
        return data if isinstance(data,dict) else {}
    except (OSError,ValueError):
        return {}

def bridge_public_url():
    for name in ('BRIDGE_PUBLIC_URL','LIGHTNING_PUBLIC_URL'):
        value=os.getenv(name,'').strip()
        if value:
            return value.rstrip('/')
    try:
        with open(PUBLIC_URL_FILE,'r',encoding='utf-8') as stream:
            value=stream.read().strip()
        return value.rstrip('/') if value.startswith(('http://','https://')) else ''
    except OSError:
        return ''

def ensure_auto_pairing(force=False):
    """Create or rotate the host pairing token; keep the old token for one grace window."""
    global AUTO_PAIRING_STATE
    if not AUTO_PAIRING_ENABLED:
        raise RuntimeError('AUTO_PAIRING_DISABLED')
    if PAIRING_VAULT_STATUS!='READY':
        raise RuntimeError('AUTO_PAIRING_VAULT_%s'%PAIRING_VAULT_STATUS)
    raw_key=secret_value('CREDENTIALS_FERNET_KEY')
    try:
        fernet=Fernet(raw_key.encode('ascii'))
    except Exception as exc:
        raise RuntimeError('AUTO_PAIR_KEY_INVALID') from exc
    now=time.time()
    with tx(True) as c:
        c.execute('''CREATE TABLE IF NOT EXISTS pairing_token_grace(
            app_hash TEXT PRIMARY KEY, pairing_id TEXT NOT NULL, expires REAL NOT NULL)''')
        c.execute('DELETE FROM pairing_token_grace WHERE expires<=?',(now,))
        state=_read_pairing_state()
        pairing_id=str(state.get('pairing_id') or '')
        row=c.execute('SELECT * FROM pairings WHERE id=?',(pairing_id,)).fetchone() if pairing_id else None
        if row is not None and row['revocation_pending']:
            # A revoked pairing can never authenticate again (auth() rejects
            # it), so reissuing its token strands sign-in on 401 forever.
            # Mint a fresh pairing; the revoked row stays for status checks.
            row=None
            pairing_id=''
        token_value=''
        if row is not None and state.get('token_enc'):
            try:
                token_value=fernet.decrypt(str(state['token_enc']).encode('ascii')).decode('ascii')
            except Exception:
                token_value=''
        if token_value and not hmac.compare_digest(digest(token_value),str(row['app_hash'] or '')):
            token_value=''
        if row is None:
            pairing_id=str(uuid.uuid4())
            token_value=token()
            c.execute('INSERT INTO pairings(id,code_hash,app_hash,expires,created) VALUES(?,?,?,?,?)',
                      (pairing_id,digest(secrets.token_urlsafe(12)),digest(token_value),now+600.0,now))
            expires=now+AUTO_PAIR_TOKEN_TTL_SECONDS
            created=now
        elif not token_value or force or float(state.get('expires_at') or 0)<=now:
            old_hash=str(row['app_hash'] or '')
            if old_hash:
                c.execute('INSERT OR REPLACE INTO pairing_token_grace(app_hash,pairing_id,expires) VALUES(?,?,?)',
                          (old_hash,pairing_id,now+AUTO_PAIR_GRACE_SECONDS))
            token_value=token()
            c.execute('UPDATE pairings SET app_hash=? WHERE id=?',(digest(token_value),pairing_id))
            expires=now+AUTO_PAIR_TOKEN_TTL_SECONDS
            created=float(state.get('created') or now)
        else:
            expires=float(state.get('expires_at') or 0)
            created=float(state.get('created') or now)
    _write_private_text(PAIRING_STATE_FILE,json.dumps({
        'pairing_id':pairing_id,
        'token_enc':fernet.encrypt(token_value.encode()).decode('ascii'),
        'created':created,'rotated_at':now,'expires_at':expires,
    }))
    AUTO_PAIRING_STATE={'paired':True,'pairing_id':pairing_id,'expires_at':expires}
    return {'pairing_id':pairing_id,'pairing_token':token_value,'expires_at':expires}

def auto_pairing_health():
    state=AUTO_PAIRING_STATE or _read_pairing_state()
    expires=float(state.get('expires_at') or 0)
    return {
        'auto_pairing':'ENABLED' if AUTO_PAIRING_ENABLED and PAIRING_VAULT_STATUS=='READY' else 'DISABLED',
        'pairing_vault':PAIRING_VAULT_STATUS,
        'paired_app':bool(expires),
        'pairing_expires_at':iso(datetime.fromtimestamp(expires,timezone.utc)) if expires else '',
    }

def auto_pair_on_boot():
    """Initialize the encrypted pairing vault on Codespaces Main only."""
    global PAIRING_VAULT_STATUS
    if BRIDGE_ROLE!='MAIN':
        return False
    if os.getenv('AUTO_PAIR_ON_BOOT','true').strip().lower() not in ('1','true','yes','on'):
        return False
    require_durable_execution()
    raw_key=secret_value('CREDENTIALS_FERNET_KEY')
    if not raw_key:
        raise RuntimeError('AUTO_PAIR_ENCRYPTION_KEY_REQUIRED')
    try:
        fernet=Fernet(raw_key.encode('ascii'))
    except Exception as exc:
        raise RuntimeError('AUTO_PAIR_ENCRYPTION_KEY_INVALID') from exc
    with tx(True) as c:
        ensure_auto_pairing_vault(c,fernet,time.time())
    PAIRING_VAULT_STATUS='READY'
    ensure_auto_pairing(force=False)
    return True


def _host_stop_prepared(connection):
    row = connection.execute(
        "SELECT value FROM host_control WHERE key='shutdown_prepared'"
    ).fetchone()
    return bool(row and row["value"] == HOST_GENERATION)


def _require_host_accepting_commands(connection):
    if _host_stop_prepared(connection):
        raise HTTPException(
            409,
            detail={
                "code": "HOST_SHUTDOWN_PREPARED",
                "message": "This Codespaces host is prepared for shutdown; new trading commands are blocked until shutdown is cancelled or the host restarts",
            },
        )


def queue_host_expiry_safety_stops(now_epoch=None):
    """Queue one non-liquidating EMERGENCY_STOP per connected account before host expiry."""
    lifecycle=host_lifecycle_state(now_epoch)
    if not lifecycle['host_shutdown_pending']:
        return 0
    queued=0
    with tx(True) as c:
        if _host_stop_prepared(c):
            return 0
        rows=c.execute(
            """SELECT p.id FROM pairings p
               JOIN managed_accounts m ON m.pairing_id=p.id
               WHERE p.consumed=1 AND m.revoked=0 AND m.account_mode IN ('DEMO','LIVE')
               ORDER BY p.id"""
        ).fetchall()
        for row in rows:
            pairing_id=row['id']
            request_id=str(uuid.uuid5(
                uuid.NAMESPACE_URL,
                'destinedfx-host-expiry-stop:' + HOST_GENERATION + ':' + pairing_id
            ))
            inserted=c.execute(
                """INSERT OR IGNORE INTO commands
                   (pairing_id,request_id,action,config,host_generation)
                   VALUES(?,?,'EMERGENCY_STOP','{}',?)""",
                (pairing_id,request_id,HOST_GENERATION)
            )
            queued += max(0,inserted.rowcount)
    return queued

def secure(request):
    if request.url.scheme == 'https':
        return
    path = request.url.path or ''
    _peer = request.client.host if request.client else ''
    _loopback = ('127.0.0.1', '::1', 'localhost', '172.30.250.1')
    # Plain HTTP is allowed only from this machine, and only when the host
    # owner enabled local HTTP. A public caller must still use HTTPS.
    if ALLOW_LOOPBACK and _peer in _loopback:
        return
    _url_host = (request.url.hostname or '').strip().lower().rstrip('.').strip('[]')
    _host_hdr = (request.headers.get('host', '') or '').strip().lower().rstrip('.')
    if _host_hdr.startswith('['):
        _host_hdr = _host_hdr[1:].split(']', 1)[0]
    elif _host_hdr.count(':') == 1:
        _host_hdr = _host_hdr.rsplit(':', 1)[0]
    _forwarded_host = (request.headers.get('x-forwarded-host', '') or '').split(',')[0].strip().lower().rstrip('.')
    if _forwarded_host.startswith('['):
        _forwarded_host = _forwarded_host[1:].split(']', 1)[0]
    elif _forwarded_host.count(':') == 1:
        _forwarded_host = _forwarded_host.rsplit(':', 1)[0]
    if ALLOW_LOOPBACK and (_url_host in ('127.0.0.1', 'localhost', '::1') or _host_hdr in ('127.0.0.1', 'localhost', '::1')):
        return
    # Render: TLS ends at Render; inside is HTTP. Trust only matching origin+host.
    _render_origin = os.getenv('RENDER_EXTERNAL_URL', '').strip()
    _forwarded_proto = request.headers.get('x-forwarded-proto', '').split(',')[0].strip().lower()
    if _render_origin.lower().startswith('https://') and _forwarded_proto == 'https':
        _expected = (urlparse(_render_origin).hostname or '').lower().rstrip('.')
        _actual = _host_hdr
        if _expected and _actual == _expected:
            return
    # Lightning terminates TLS at its proxy and forwards plain HTTP. Trust a
    # request only when the forwarded host is one of the Lightning host names.
    for _h in (_url_host, _host_hdr, _forwarded_host):
        if _h.endswith('.studios.litng.ai') or _h.endswith('.lightning.ai') or _h.endswith('.litng.ai'):
            return
    # Local analyzer publisher over plain HTTP (existing narrow exception).
    if path in ('/v1/analyzer/market-heartbeat', '/v1/analyzer/market-selection') and _peer in _loopback:
        return
    if os.getenv('DEBUG_SECURE', '').strip() == '1':
        logging.warning(
            'SECURE-DEBUG scheme=%s host_hdr=%s url_host=%s peer=%s xfp=%s xff=%s cf_ip=%s path=%s ALLOW_LOOPBACK=%s RENDER_EXTERNAL_URL=%s BRIDGE_ROLE=%s',
            request.url.scheme, request.headers.get('host', ''), _url_host, _peer,
            request.headers.get('x-forwarded-proto', ''), request.headers.get('x-forwarded-for', ''),
            request.headers.get('cf-connecting-ip', ''), path, ALLOW_LOOPBACK,
            _render_origin, BRIDGE_ROLE)
        print('SECURE-DEBUG scheme=%s host_hdr=%s url_host=%s peer=%s xfp=%s xff=%s cf_ip=%s path=%s ALLOW_LOOPBACK=%s RENDER_EXTERNAL_URL=%s BRIDGE_ROLE=%s' % (
            request.url.scheme, request.headers.get('host', ''), _url_host, _peer,
            request.headers.get('x-forwarded-proto', ''), request.headers.get('x-forwarded-for', ''),
            request.headers.get('cf-connecting-ip', ''), path, ALLOW_LOOPBACK,
            _render_origin, BRIDGE_ROLE), flush=True)
    raise HTTPException(400, 'HTTPS is required')
def request_host(request):
    raw=(request.headers.get('host') or getattr(request.url,'hostname','') or '').strip().lower().rstrip('.')
    if raw.startswith('['): return raw[1:].split(']',1)[0]
    if raw.count(':')==1: return raw.rsplit(':',1)[0]
    return raw
def host_is_loopback(request):
    return request_host(request) in LOOPBACK_HOSTS
def client_ip(request):
    peer=request.client.host if request.client else 'unknown'
    if host_is_loopback(request): return 'local-loopback'
    if peer in LOOPBACK_HOSTS:
        # Cloudflare Tunnel connects over loopback. Prefer Cloudflare's single-IP
        # visitor header, then retain the existing last-entry X-Forwarded-For fallback.
        candidates=[
            request.headers.get('cf-connecting-ip',''),
            request.headers.get('x-forwarded-for','').split(',')[-1],
        ]
        for candidate in candidates:
            candidate=candidate.strip()
            if not candidate or len(candidate)>64:
                continue
            try:
                return str(ipaddress.ip_address(candidate))
            except ValueError:
                continue
        return 'public-unknown'
    return peer
def public_host_guard(request):
    if not PUBLIC_EXPOSURE: return None
    if (request.url.path in ('/v1/analyzer/market-heartbeat','/v1/analyzer/market-selection')
            and analyzer_feed_local_peer(request)):
        return None
    host=request.headers.get('host','').split(':')[0].strip('[]').lower().rstrip('.')
    if host==EXPECTED_PUBLIC_HOST or host in LOOPBACK_HOSTS: return None
    return JSONResponse({'detail':{'code':'HOST_NOT_ALLOWED'}},421)
def ip_guard_precheck(request):
    if not PUBLIC_EXPOSURE or request.url.path=='/health/live' or host_is_loopback(request): return None
    ip=client_ip(request); t=time.time()
    with tx(immediate=True) as c:
        row=c.execute('SELECT * FROM ip_guard WHERE ip=?',(ip,)).fetchone()
        if row and row['locked_until']>t:
            return JSONResponse({'detail':{'code':'TEMPORARILY_LOCKED'}},429,headers={'Retry-After':str(int(row['locked_until']-t)+1)})
        if row and t-row['window']<60:
            if row['count']>=IP_RATE:
                return JSONResponse({'detail':'Per-IP request rate limit exceeded'},429,headers={'Retry-After':'60'})
            c.execute('UPDATE ip_guard SET count=count+1 WHERE ip=?',(ip,))
        elif row:
            c.execute('UPDATE ip_guard SET window=?,count=1 WHERE ip=?',(t,ip))
        else:
            c.execute('INSERT INTO ip_guard(ip,window,count,fails,fail_window,locked_until) VALUES(?,?,1,0,?,0)',(ip,t,t))
    return None
def record_auth_failure(request):
    if not PUBLIC_EXPOSURE or request.url.path.startswith('/health/') or host_is_loopback(request): return
    ip=client_ip(request); t=time.time()
    with tx(immediate=True) as c:
        row=c.execute('SELECT fails,fail_window FROM ip_guard WHERE ip=?',(ip,)).fetchone()
        if row is None: return
        fails=row['fails']+1 if t-row['fail_window']<AUTH_FAIL_WINDOW_SECONDS else 1
        window_start=row['fail_window'] if fails>1 else t
        locked=t+LOCKOUT_SECONDS if fails>=AUTH_FAIL_LIMIT else 0
        c.execute('UPDATE ip_guard SET fails=?,fail_window=?,locked_until=? WHERE ip=?',(0 if locked else fails,window_start,locked,ip))
def issue_owner_bootstrap_code():
    code=secrets.token_urlsafe(16); t=time.time()
    with tx(immediate=True) as c:
        c.execute('DELETE FROM owner_bootstrap WHERE expires<? OR used=1',(t,))
        c.execute('INSERT INTO owner_bootstrap(code_hash,expires,used) VALUES(?,?,0)',(digest(code),t+BOOTSTRAP_TTL_SECONDS))
    return code,int(BOOTSTRAP_TTL_SECONDS)
def consume_owner_bootstrap_code(code):
    if not code or len(code)>200: return False
    t=time.time()
    with tx(immediate=True) as c:
        rows=c.execute('SELECT code_hash FROM owner_bootstrap WHERE used=0 AND expires>?',(t,)).fetchall()
        wanted=digest(code)
        found=next((r for r in rows if hmac.compare_digest(r['code_hash'],wanted)),None)
        if found is None: return False
        c.execute('UPDATE owner_bootstrap SET used=1 WHERE code_hash=? AND used=0',(wanted,))
        return c.total_changes>=1
def rotate_all_app_tokens():
    # Existing app tokens stop working; the app shows its re-pair state. Ledgers are kept.
    with tx(immediate=True) as c:
        c.execute("UPDATE pairings SET app_hash='revoked:'||id")
        return c.total_changes
@app.middleware('http')
async def limits(request:Request, call_next):
    stop_marker=os.path.join(HOST_CONTROL_DIR,'stop.request')
    if request.method in ('POST','PUT','PATCH','DELETE') and os.path.exists(stop_marker) and request.url.path not in ('/v1/app/host/cancel-stop',):
        return JSONResponse({'detail':{'code':'HOST_DRAINING','message':'Host shutdown is pending; new commands are temporarily blocked'}},503)
    secure(request)
    blocked=public_host_guard(request)
    if blocked is not None: return blocked
    blocked=ip_guard_precheck(request)
    if blocked is not None: return blocked
    try:
        access_settings=cloudflare_access_settings()
    except ValueError:
        return JSONResponse({'detail':{'code':'ACCESS_VALIDATION_MISCONFIGURED'}},503)
    local_analyzer_publisher = (
        request.url.path in ('/v1/analyzer/market-heartbeat','/v1/analyzer/market-selection')
        and analyzer_feed_local_peer(request)
    )
    if access_settings is not None and request.url.path != '/health/live' and not local_analyzer_publisher:
        assertion=request.headers.get('cf-access-jwt-assertion','').strip()
        if not assertion: return JSONResponse({'detail':{'code':'ACCESS_ASSERTION_REQUIRED'}},401)
        try: valid_access=validate_cloudflare_assertion(assertion)
        except Exception: valid_access=False
        if not valid_access: return JSONResponse({'detail':{'code':'ACCESS_ASSERTION_INVALID'}},401)
    authorization=request.headers.get('authorization','').strip()
    if authorization and not request.url.path.startswith('/health/'):
        token_hash=digest(authorization)
        window=int(time.time()//60)
        with tx(immediate=True) as c:
            row=c.execute('SELECT window,count FROM request_rate WHERE token_hash=?',(token_hash,)).fetchone()
            if row and row['window']==window and row['count']>=TOKEN_RATE:
                return JSONResponse({'detail':'Per-token request rate limit exceeded'},429,headers={'Retry-After':'60'})
            c.execute('''INSERT INTO request_rate(token_hash,window,count) VALUES(?,?,1)
                ON CONFLICT(token_hash) DO UPDATE SET
                count=CASE WHEN request_rate.window=excluded.window THEN request_rate.count+1 ELSE 1 END,
                window=excluded.window''',(token_hash,window))
    if request.method in ('POST','PUT','PATCH'):
        try: length=int(request.headers.get('content-length','0'))
        except ValueError: return JSONResponse({'detail':'Invalid content length'},400)
        if length>MAX_BODY: return JSONResponse({'detail':'Request body too large'},413)
        body=bytearray()
        async def read_body():
            async for chunk in request.stream():
                if len(body)+len(chunk)>MAX_BODY: return False
                body.extend(chunk)
            return True
        try: within_limit=await asyncio.wait_for(read_body(),BODY_READ_TIMEOUT_SECONDS)
        except asyncio.TimeoutError: return JSONResponse({'detail':'Request body timed out'},408)
        if not within_limit: return JSONResponse({'detail':'Request body too large'},413)
        request._body=bytes(body)
    response=await call_next(request)
    if response.status_code==401: record_auth_failure(request)
    return response
class Pair(BaseModel): model_config=ConfigDict(extra='forbid')
class GitHubTokenRevoke(BaseModel):
    model_config=ConfigDict(extra='forbid')
    access_token:str=Field(min_length=20,max_length=4096)


class ManagedAccount(BaseModel):
    model_config=ConfigDict(extra='forbid')
    login:str=Field(min_length=1,max_length=20); server:str=Field(min_length=1,max_length=128); password:str=Field(min_length=1,max_length=512); access_type:str; account_mode:str|None=None; consent:bool
    broker_brand:str=Field(default='UNKNOWN',min_length=1,max_length=20)
    cost_model:str=Field(default='OBSERVED_ROUND_TURN',min_length=1,max_length=40)
    commission_per_lot:float=Field(default=0.0,ge=0,allow_inf_nan=False)
    cost_evidence:str=Field(default='',max_length=512)
    isolation_attestation_id:str|None=Field(default=None,min_length=1,max_length=128)
    credential_generation:str=Field(default='',min_length=0,max_length=128)
class BrokerServerCreate(BaseModel):
    model_config=ConfigDict(extra='forbid')
    broker_brand:str=Field(min_length=1,max_length=20)
    server:str=Field(min_length=1,max_length=96)
    company:str=Field(default='',max_length=120)
    account_mode:str=Field(min_length=4,max_length=4)
class BrokerServerUpdate(BaseModel):
    model_config=ConfigDict(extra='forbid')
    server:str|None=Field(default=None,min_length=1,max_length=96)
    company:str|None=Field(default=None,max_length=120)
    account_mode:str|None=Field(default=None,min_length=4,max_length=4)
    enabled:bool|None=None
class BrokerServerSync(BaseModel):
    model_config=ConfigDict(extra='forbid')
    broker_brand:str=Field(min_length=1,max_length=20)
    account_mode:str=Field(min_length=4,max_length=4)
class SavedAccountCreate(BaseModel):
    model_config=ConfigDict(extra='forbid')
    login:str=Field(pattern=r'^[0-9]{1,20}$')
    server:str=Field(min_length=1,max_length=128)
    password:str=Field(min_length=1,max_length=512)
    broker_brand:str=Field(min_length=2,max_length=40)
    account_mode:str=Field(min_length=4,max_length=4)
    nickname:str=Field(default='',max_length=80)
class SavedAccountUpdate(BaseModel):
    model_config=ConfigDict(extra='forbid')
    broker_brand:str|None=Field(default=None,min_length=2,max_length=40)
    account_mode:str|None=Field(default=None,min_length=4,max_length=4)
    nickname:str|None=Field(default=None,max_length=80)
    password:str|None=Field(default=None,min_length=1,max_length=512)
class WorkerClaim(BaseModel):
    model_config=ConfigDict(extra='forbid')
    worker_id:str=Field(min_length=1,max_length=128)
    active_terminals:int=Field(default=0,ge=0,le=16)
    max_terminals:int=Field(default=1,ge=1,le=16)
    pause_provisioning:bool=False
    attestation:dict|None=None
class WorkerProvision(BaseModel):
    model_config=ConfigDict(extra='forbid')
    worker_id:str=Field(pattern=r'^[A-Za-z0-9._-]{1,128}$')
    expires_in_seconds:int=Field(default=86400,ge=300,le=90*86400)
class WorkerAttestation(BaseModel):
    model_config=ConfigDict(extra='forbid')
    pairing_id:str=Field(min_length=1,max_length=128)
    worker_id:str=Field(min_length=1,max_length=128)
    job_id:str|None=Field(default=None,min_length=1,max_length=128)
    slot_id:str=Field(min_length=1,max_length=128)
    linux_user:str|None=Field(default=None,min_length=1,max_length=32)
    linux_uid:int=Field(gt=0)
    slot_root:str|None=Field(default=None,min_length=1,max_length=512)
    terminal_home:str|None=Field(default=None,min_length=1,max_length=512)
    wine_prefix:str=Field(min_length=1,max_length=512)
    terminal_path:str=Field(min_length=1,max_length=512)
    xauthority:str|None=Field(default=None,min_length=1,max_length=512)
    display:str|None=Field(default=None,min_length=2,max_length=4)
    xvfb_pid:int|None=Field(default=None,gt=1)
    xvfb_start_ticks:int|None=Field(default=None,gt=0)
    process_identity:str=Field(min_length=1,max_length=512)
    ea_identity:str=Field(min_length=1,max_length=256)
    broker_brand:str=Field(min_length=1,max_length=20)
    login:str=Field(pattern=r'^[0-9]{1,20}$')
    server:str=Field(min_length=1,max_length=128)
    account_mode:str=Field(pattern=r'^(DEMO|LIVE)$')
    host_generation:str=Field(min_length=1,max_length=128)
    issued_at:float=Field(gt=0)
    expires_at:float=Field(gt=0)
    nonce:str=Field(min_length=16,max_length=128)
    signature:str=Field(pattern=r'^[0-9a-f]{64}$')
class WorkerAttestationFinalize(BaseModel):
    model_config=ConfigDict(extra='forbid')
    attestation_id:str=Field(min_length=1,max_length=128)
    worker_id:str=Field(min_length=1,max_length=128)
    terminal_path:str=Field(min_length=1,max_length=512)
    process_identity:str=Field(min_length=1,max_length=512)
    ea_identity:str=Field(min_length=1,max_length=256)
    pid:int|None=Field(default=None,gt=1)
    process_start_ticks:int|None=Field(default=None,gt=0)
    signature:str=Field(pattern=r'^[0-9a-f]{64}$')

class WorkerUpdate(BaseModel):
    model_config=ConfigDict(extra='forbid')
    status:str; worker_id:str=Field(min_length=1,max_length=128); error_code:str|None=Field(default=None,max_length=64); error_message:str|None=Field(default=None,max_length=200)

class Claim(BaseModel): model_config=ConfigDict(extra='forbid'); pairing_code:str=Field(min_length=8,max_length=64); terminal_instance_id:str=Field(min_length=1,max_length=128); account:dict[str,str]
class Command(BaseModel): model_config=ConfigDict(extra='forbid'); request_id:str=Field(min_length=1,max_length=64); action:str; config:dict[str,Any]
class AckResult(BaseModel): model_config=ConfigDict(extra='forbid'); ticket:str; status:str; message:str=Field(default='',max_length=1000)
class Ack(BaseModel): model_config=ConfigDict(extra='forbid'); outcome:str; state:str; message:str=Field(default='',max_length=1000); results:list[AckResult]|None=None
class LiveAuthorization(BaseModel):
    model_config=ConfigDict(extra='forbid')
    challenge_id:str=Field(min_length=1,max_length=128)
    typed_confirmation:str=Field(min_length=8,max_length=256)
    step_up_assertion:str=Field(default='',max_length=8192)
class DemoPassEvidence(BaseModel):
    model_config=ConfigDict(extra='forbid')
    evidence_version:StrictInt=Field(ge=1,le=1)
    pairing_id:StrictStr=Field(min_length=1,max_length=128)
    broker:StrictStr=Field(min_length=1,max_length=20)
    mode:StrictStr=Field(min_length=1,max_length=16)
    status:StrictStr=Field(min_length=1,max_length=16)
    account_login:StrictStr=Field(pattern=r'^[0-9]{1,20}$')
    server:StrictStr=Field(min_length=1,max_length=128)
    credential_generation:StrictStr=Field(min_length=1,max_length=128)
    worker_id:StrictStr=Field(min_length=1,max_length=128)
    worker_generation:StrictInt=Field(ge=1)
    host_generation:StrictStr=Field(min_length=1,max_length=128)
    soak_days:StrictInt=Field(ge=5,le=7)
    accepted_days:list[StrictStr]=Field(min_length=5,max_length=7)
    restart_instances:StrictInt=Field(ge=2)
    closed_trade_count:StrictInt=Field(ge=1)
    order_lifecycle_pass:StrictBool
    daily_reconciliation_pass:StrictBool
    restart_test_pass:StrictBool
    risk_controls_pass:StrictBool
    evidence_paths:list[StrictStr]=Field(min_length=5,max_length=7)
    bridge_proof:StrictStr=Field(pattern=r'^[0-9a-f]{64}$')

def demo_pass_bridge_proof(evidence):
    """Checksum the canonical evidence payload, excluding its own checksum.

    This binds the submitted fields to one exact document; it is not a broker
    signature or proof that referenced files were independently inspected.
    """
    payload=evidence.model_dump(mode='json') if isinstance(evidence,DemoPassEvidence) else dict(evidence)
    payload.pop('bridge_proof',None)
    raw=json.dumps(payload,sort_keys=True,separators=(',',':'),allow_nan=False)
    return hashlib.sha256(raw.encode('utf-8')).hexdigest()

class DemoAcceptanceRequest(BaseModel):
    model_config=ConfigDict(extra='forbid')
    confirm_demo:StrictBool
    evidence_document:StrictStr=Field(min_length=1,max_length=65536)
class LiveProfileAssociationRequest(BaseModel):
    model_config=ConfigDict(extra='forbid')
    demo_pairing_id:str=Field(min_length=1,max_length=128)
    demo_acceptance_id:str=Field(min_length=1,max_length=128)
    confirm_association:StrictBool
class CloseAllConfirmation(BaseModel): model_config=ConfigDict(extra='forbid'); confirm_close_all:StrictBool
class AnalysisCandle(BaseModel):
    model_config=ConfigDict(extra='forbid')
    timestamp_ms:StrictInt=Field(gt=0)
    open:float=Field(gt=0,allow_inf_nan=False)
    high:float=Field(gt=0,allow_inf_nan=False)
    low:float=Field(gt=0,allow_inf_nan=False)
    close:float=Field(gt=0,allow_inf_nan=False)
    volume:float=Field(default=0.0,ge=0,allow_inf_nan=False)
    complete:StrictBool=True
    source:StrictStr=Field(min_length=1,max_length=128)
    retrieved_at_ms:StrictInt=Field(gt=0)
class AnalysisRequest(BaseModel):
    model_config=ConfigDict(extra='forbid')
    request_id:StrictStr=Field(min_length=1,max_length=64)
    symbol:StrictStr=Field(min_length=1,max_length=64)
    timeframe:StrictStr=Field(min_length=1,max_length=16)
    strategy_id:StrictStr=Field(min_length=1,max_length=64)
class ProviderCandle(BaseModel):
    model_config=ConfigDict(extra='forbid')
    timestamp_ms:StrictInt=Field(gt=0)
    open:StrictFloat=Field(gt=0,allow_inf_nan=False)
    high:StrictFloat=Field(gt=0,allow_inf_nan=False)
    low:StrictFloat=Field(gt=0,allow_inf_nan=False)
    close:StrictFloat=Field(gt=0,allow_inf_nan=False)
    volume:StrictFloat=Field(ge=0,allow_inf_nan=False)
    complete:StrictBool
class ProviderQuote(BaseModel):
    model_config=ConfigDict(extra='forbid')
    symbol:StrictStr=Field(min_length=1,max_length=64)
    bid:StrictFloat=Field(gt=0,allow_inf_nan=False)
    ask:StrictFloat=Field(gt=0,allow_inf_nan=False)
    timestamp_ms:StrictInt=Field(gt=0)
class ProviderSnapshot(BaseModel):
    model_config=ConfigDict(extra='forbid')
    provider_id:StrictStr=Field(min_length=1,max_length=128)
    symbol:StrictStr=Field(min_length=1,max_length=64)
    timeframe:StrictStr=Field(min_length=1,max_length=16)
    quote:ProviderQuote
    candles:list[ProviderCandle]=Field(min_length=1,max_length=500)
class AnalysisResponse(BaseModel):
    model_config=ConfigDict(extra='forbid')
    symbol:StrictStr
    strategy_id:StrictStr
    strategy_version:StrictStr
    timeframe:StrictStr
    state:StrictStr
    direction:StrictStr
    entry:float|None=None
    stop_loss:float|None=None
    take_profit:float|None=None
    reward_to_risk:float|None=None
    confidence_score:StrictInt
    score_basis:list[StrictStr]
    evidence:list[StrictStr]
    reason:StrictStr
    rejection_reasons:list[StrictStr]
    source:StrictStr
    candle_timestamp_ms:StrictInt
    provider_retrieved_at_ms:StrictInt
    quote_bid:float
    quote_ask:float
    quote_retrieved_at_ms:StrictInt
    quote_source:StrictStr
    server_now_ms:StrictInt
    executable:StrictBool

    @model_validator(mode='after')
    def validate_candidate_geometry(self):
        if self.state != 'CANDIDATE':
            return self
        if self.direction not in ('LONG', 'SHORT') or None in (self.entry, self.stop_loss, self.take_profit, self.reward_to_risk):
            raise ValueError('Candidate requires direction, entry, stop, target and reward-to-risk')
        entry=float(self.entry); stop=float(self.stop_loss); target=float(self.take_profit)
        if not all(math.isfinite(value) and value > 0 for value in (entry, stop, target)):
            raise ValueError('Candidate prices must be finite and positive')
        risk=entry-stop if self.direction=='LONG' else stop-entry
        reward=target-entry if self.direction=='LONG' else entry-target
        rr=float(self.reward_to_risk)
        computed=reward/risk if risk>0 else float('nan')
        if risk<=0 or reward<=0 or not math.isfinite(computed) or computed<2.0 or not math.isfinite(rr) or abs(computed-rr)>0.02:
            raise ValueError('Candidate stop/target geometry is invalid for its direction')
        return self

class Position(BaseModel):
    model_config=ConfigDict(extra='forbid')
    ticket:StrictInt|StrictStr; position_id:StrictInt|StrictStr; symbol:str=Field(max_length=64); direction:str=Field(max_length=16); volume:float=Field(gt=0,allow_inf_nan=False); open_price:float=Field(gt=0,allow_inf_nan=False); stop_loss:float=Field(ge=0,allow_inf_nan=False); take_profit:float=Field(ge=0,allow_inf_nan=False); floating_profit:float=Field(allow_inf_nan=False); commission:float|None=Field(default=None,allow_inf_nan=False); swap:float=Field(allow_inf_nan=False); fees:float|None=Field(default=None,allow_inf_nan=False)
    managed_by_ea:StrictBool|None=None
class ClosedDeal(BaseModel):
    model_config=ConfigDict(extra='forbid')
    ticket:StrictInt|StrictStr; position_id:StrictInt|StrictStr; symbol:str=Field(max_length=64); closed_at:str=Field(max_length=64); profit:float=Field(allow_inf_nan=False); commission:float=Field(allow_inf_nan=False); swap:float=Field(allow_inf_nan=False); fees:float|None=Field(default=None,allow_inf_nan=False)
class ActiveOrder(BaseModel):
    model_config=ConfigDict(extra='forbid')
    ticket:StrictInt|StrictStr; position_id:StrictInt|StrictStr=0; symbol:str=Field(max_length=64); direction:str=Field(max_length=16); state:str=Field(max_length=32)
    volume:float=Field(gt=0,allow_inf_nan=False); remaining_volume:float=Field(gt=0,allow_inf_nan=False); open_price:float=Field(gt=0,allow_inf_nan=False)
    stop_loss:float=Field(ge=0,allow_inf_nan=False); take_profit:float=Field(ge=0,allow_inf_nan=False)
    managed_by_ea:StrictBool|None=None
class Account(BaseModel):
    model_config=ConfigDict(extra='forbid')
    login:str=Field(min_length=1,max_length=128); server:str=Field(min_length=1,max_length=128); company:str=Field(min_length=1,max_length=128); currency:str=Field(min_length=1,max_length=16); account_mode:str
    balance:float|None=Field(default=None,ge=0,allow_inf_nan=False); equity:float|None=Field(default=None,ge=0,allow_inf_nan=False); margin:float|None=Field(default=None,ge=0,allow_inf_nan=False); free_margin:float|None=Field(default=None,ge=0,allow_inf_nan=False); margin_level:float|None=Field(default=None,ge=0,allow_inf_nan=False); leverage:int|None=Field(default=None,gt=0); profit_today:float|None=Field(default=None,allow_inf_nan=False)  # forex gate daily P/L evidence
class TerminalQuote(BaseModel):
    model_config=ConfigDict(extra='forbid')
    symbol:StrictStr=Field(min_length=1,max_length=64)
    bid:float=Field(gt=0,allow_inf_nan=False)
    ask:float=Field(gt=0,allow_inf_nan=False)
    digits:StrictInt=Field(default=5,ge=0,le=12)
    timestamp_ms:StrictInt=Field(gt=0)
    # Forex gate symbol-spec evidence (EA-published; absent = blocked).
    tick_value:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    tick_size:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    contract_size:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    min_lot:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    max_lot:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    lot_step:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    stop_level_pts:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    freeze_level_pts:float|None=Field(default=None,ge=0,allow_inf_nan=False)
    margin_per_lot:float|None=Field(default=None,ge=0,allow_inf_nan=False)

    @model_validator(mode='after')
    def validate_two_sided_quote(self):
        if self.ask < self.bid:
            raise ValueError('Terminal quote ask must be greater than or equal to bid')
        if any(ord(ch)<32 or ord(ch)==127 for ch in self.symbol):
            raise ValueError('Terminal quote symbol contains control characters')
        return self

class TerminalCandle(BaseModel):
    model_config=ConfigDict(extra='forbid')
    symbol:StrictStr=Field(min_length=1,max_length=64)
    timeframe:StrictStr=Field(min_length=2,max_length=3)
    timestamp_ms:StrictInt=Field(gt=0)
    open:float=Field(gt=0,allow_inf_nan=False)
    high:float=Field(gt=0,allow_inf_nan=False)
    low:float=Field(gt=0,allow_inf_nan=False)
    close:float=Field(gt=0,allow_inf_nan=False)
    volume:float=Field(ge=0,allow_inf_nan=False)
    complete:StrictBool=True

    @model_validator(mode='after')
    def validate_terminal_ohlc(self):
        if self.timeframe not in {'M1','M5','M15','M30','H1','H4','D1','W1'}:
            raise ValueError('Unsupported terminal candle timeframe')
        if self.high < max(self.open,self.close,self.low) or self.low > min(self.open,self.close,self.high):
            raise ValueError('Terminal OHLC values are inconsistent')
        if any(ord(ch)<32 or ord(ch)==127 for ch in self.symbol):
            raise ValueError('Terminal candle symbol contains control characters')
        if not self.complete:
            raise ValueError('Only completed terminal candles are accepted')
        return self

class AnalyzerMarketSelection(BaseModel):
    model_config=ConfigDict(extra='forbid')
    symbol:StrictStr=Field(min_length=1,max_length=32)
    timeframe:StrictStr=Field(min_length=2,max_length=3)

    @model_validator(mode='after')
    def validate_selection(self):
        if self.symbol.strip()!=self.symbol or not re.fullmatch(r'[A-Za-z0-9._# -]{1,32}',self.symbol):
            raise ValueError('Invalid MT5 Analyzer symbol')
        if self.timeframe not in {'M1','M5','M15','M30','H1','H4','D1','W1'}:
            raise ValueError('Unsupported MT5 Analyzer timeframe')
        return self

class AnalyzerMarketHeartbeat(BaseModel):
    model_config=ConfigDict(extra='forbid')
    terminal_connected:StrictBool
    account_login:StrictStr=Field(default='',max_length=20)
    account_server:StrictStr=Field(default='',max_length=128)
    account_mode:StrictStr=Field(default='',max_length=8)
    symbols:list[StrictStr]=Field(default_factory=list,max_length=128)
    broker_quotes:list[TerminalQuote]=Field(default_factory=list,max_length=128)
    broker_candles:list[TerminalCandle]=Field(default_factory=list,max_length=8000)

    @model_validator(mode='after')
    def validate_market_identity_and_symbols(self):
        if self.terminal_connected and (
            not re.fullmatch(r'[0-9]{1,20}',self.account_login) or
            not self.account_server.strip() or self.account_server.strip()!=self.account_server or
            self.account_mode not in {'DEMO','LIVE'}
        ):
            raise ValueError('Connected MT5 Analyzer feed must report its exact login, server and DEMO/LIVE mode')
        clean=[]
        seen=set()
        for value in self.symbols:
            symbol=value.strip()
            if symbol!=value or not re.fullmatch(r'[A-Za-z0-9._# -]{1,32}',symbol):
                raise ValueError('Invalid MT5 Market Watch symbol')
            key=symbol.upper()
            if key not in seen:
                seen.add(key)
                clean.append(symbol)
        self.symbols=clean
        return self

class Heartbeat(BaseModel):
    model_config=ConfigDict(extra='forbid')
    state:str; timestamp:str; terminal_connected:bool; trade_allowed:bool; account:Account; configuration:dict[str,Any]=Field(default_factory=dict); last_signal:Any=None; last_error:str=Field(default='',max_length=1000); open_positions:list[Position]; active_orders:list[ActiveOrder]=Field(default_factory=list); closed_deals:list[ClosedDeal]; news_verdict:dict[str,Any]=Field(default_factory=dict); cancelled_order_tickets:list[str]=Field(default_factory=list);     broker_quotes:list[TerminalQuote]=Field(default_factory=list,max_length=128); broker_candles:list[TerminalCandle]=Field(default_factory=list,max_length=8000); active_chart_symbol:str=Field(default='',max_length=32); active_chart_timeframe:str=Field(default='M15',min_length=2,max_length=3); sizing:dict[str,Any]=Field(default_factory=dict); scanner:dict[str,Any]=Field(default_factory=dict)

def relevant_news_currencies(symbol):
    s=''.join(ch for ch in (symbol or '').upper() if ch.isalnum())
    explicit={'XAUUSD':{'XAU','USD'},'XAGUSD':{'XAG','USD'},'XPTUSD':{'XPT','USD'},'BTCUSD':{'BTC','USD'},'ETHUSD':{'ETH','USD'},'US30':{'USD'},'NAS100':{'USD'},'US100':{'USD'},'SPX500':{'USD'},'GER40':{'EUR'},'UK100':{'GBP'},'JPN225':{'JPY'}}
    if s in explicit: return explicit[s]
    # Explicitly known Deriv synthetic indices have no currency-macro exposure.
    # Unknown index-like names remain unsupported and fail closed.
    if re.fullmatch(
        r"(?:VOLATILITY[0-9]+(?:1S)?INDEX|V[0-9]+(?:1S)?|1HZ[0-9]+V|"
        r"BOOM[0-9]+INDEX|CRASH[0-9]+INDEX|STEPINDEX|JUMP[0-9]+INDEX|"
        r"RANGEBREAK[0-9]+INDEX|DRIFTSWITCH[0-9]+INDEX|DEX[0-9]+(?:UP|DOWN)?)",
        s,
    ):
        return set()
    currencies={'USD','EUR','GBP','JPY','CHF','CAD','AUD','NZD','CNH','NOK','SEK','SGD','HKD','ZAR','MXN','TRY','PLN'}
    # Broker prefixes/suffixes are tolerated only when the first six characters are a known FX pair.
    if len(s)>=6 and s[:3] in currencies and s[3:6] in currencies: return {s[:3],s[3:6]}
    return None

def validate_news_verdict(v, symbol=None, at=None):
    if not isinstance(v,dict): return False,'NEWS UNKNOWN: verdict missing'
    status=str(v.get('status','')).upper(); retrieved=v.get('retrieved_at_ms'); coverage_from=v.get('coverage_from_ms'); coverage_to=v.get('coverage_to_ms')
    source=v.get('source'); affected=v.get('affected_currencies')
    if status not in ('CLEAR','HIGH_IMPACT_WINDOW','UNKNOWN') or not isinstance(source,str) or not source.strip() or not isinstance(affected,list) or not all(isinstance(x,str) and x.strip() for x in affected) or not all(isinstance(x,(int,float)) and math.isfinite(x) for x in (retrieved,coverage_from,coverage_to)):
        return False,'NEWS UNKNOWN: malformed or unauthenticated verdict'
    t=(at or time.time()*1000); max_age=max(1,NEWS_MAX_AGE)*1000
    if retrieved>t+60000 or t-retrieved>max_age or coverage_from>t or coverage_to<t+NEWS_BEFORE*1000: return False,'NEWS UNKNOWN: stale or incomplete calendar coverage'
    source_generated=v.get('source_generated_at_ms')
    if source_generated is not None:
        # Public event tables may be cached for 15 minutes while their server clock stays current.
        if not isinstance(source_generated,(int,float)) or not math.isfinite(source_generated) or source_generated>t+60000 or t-source_generated>max(NEWS_MAX_AGE,960)*1000:
            return False,'NEWS UNKNOWN: source calendar snapshot is stale'
    relevant=relevant_news_currencies(symbol) if symbol else None
    if symbol and relevant is None: return False,'NEWS UNKNOWN: instrument relevance mapping unavailable'
    currencies={str(x).upper() for x in affected}
    if relevant and not relevant.intersection(currencies): return True,'NEWS CLEAR: no relevant affected currency'
    if status=='CLEAR': return True,'NEWS CLEAR'
    if status=='HIGH_IMPACT_WINDOW':
        event_ms=v.get('event_time_ms'); currency=v.get('currency')
        if not isinstance(event_ms,(int,float)) or not math.isfinite(event_ms) or not isinstance(currency,str) or not currency.strip(): return False,'NEWS UNKNOWN: high-impact event evidence is incomplete'
        if t < event_ms-NEWS_BEFORE*1000 or t > event_ms+NEWS_AFTER*1000: return True,'NEWS CLEAR: high-impact event is outside blackout window'
        return False,'HIGH-IMPACT NEWS — TRADING BLOCKED'
    return False,'NEWS UNKNOWN — TRADING BLOCKED'

def _parse_utc_ms(value):
    if not isinstance(value,str) or not value.strip(): return None
    try:
        dt=datetime.fromisoformat(value.strip().replace('Z','+00:00'))
        if dt.tzinfo is None: return None
        return int(dt.astimezone(timezone.utc).timestamp()*1000)
    except (TypeError,ValueError,OverflowError): return None

def _unknown_news(source='unavailable',detail='NEWS UNKNOWN: provider unavailable or malformed'):
    return {'status':'UNKNOWN','detail':detail,'source':source,'affected_currencies':[],
            'max_age_seconds':NEWS_MAX_AGE,'blackout_before_seconds':NEWS_BEFORE,'blackout_after_seconds':NEWS_AFTER}

def _showmytrades_news(symbol):
    relevant=relevant_news_currencies(symbol)
    supported={'USD','EUR','GBP','JPY','AUD','NZD','CAD','CHF','CNY'}
    if relevant == set():
        # Known synthetic indices do not have currency-macro event exposure.
        # This is a narrowly scoped calendar verdict, not permission to trade.
        now_ms=int(time.time()*1000)
        return {
            'status':'CLEAR',
            'source':'DestinedFX known synthetic-index macro policy',
            'affected_currencies':[],
            'retrieved_at_ms':now_ms,
            'coverage_from_ms':now_ms-60_000,
            'coverage_to_ms':now_ms+(max(NEWS_BEFORE,NEWS_AFTER,60)+60)*1000,
            'max_age_seconds':NEWS_MAX_AGE,
            'blackout_before_seconds':NEWS_BEFORE,
            'blackout_after_seconds':NEWS_AFTER,
            'detail':'NEWS CLEAR: recognized synthetic index has no currency-macro exposure',
        }
    if not relevant: return _unknown_news('ShowMyTrades Economic Calendar','NEWS UNKNOWN: instrument relevance mapping unavailable')
    currencies=sorted({'CNY' if c=='CNH' else c for c in relevant})
    if not set(currencies).issubset(supported):
        return _unknown_news('ShowMyTrades Economic Calendar','NEWS UNKNOWN: calendar does not cover every instrument currency')
    if NEWS_BEFORE<0 or NEWS_AFTER<0 or NEWS_AFTER>21600 or NEWS_BEFORE>29*86400:
        return _unknown_news('ShowMyTrades Economic Calendar','NEWS UNKNOWN: configured blackout exceeds provider coverage')
    days=max(2,min(30,math.ceil(max(NEWS_BEFORE,1)/86400)+1))
    query=urlencode({'currency':','.join(currencies),'impact':'high','days':days,'format':'json'})
    request=urllib.request.Request(NEWS_PROVIDER_URL.rstrip('/')+'?'+query,headers={
        'Accept':'application/json','User-Agent':'DestinedFXAnalyzer/1.0'
    })
    source='ShowMyTrades Economic Calendar'
    try:
        with urllib.request.urlopen(request,timeout=8) as response:
            if response.headers.get_content_type()!='application/json':
                return _unknown_news(source,'NEWS UNKNOWN: calendar returned a non-JSON content type')
            raw=response.read(256*1024+1)
        if len(raw)>256*1024: return _unknown_news(source,'NEWS UNKNOWN: calendar response exceeded size limit')
        payload=json.loads(raw.decode('utf-8'))
        if not isinstance(payload,dict) or not isinstance(payload.get('events'),list) or len(payload['events'])>5000:
            return _unknown_news(source,'NEWS UNKNOWN: calendar response schema is invalid')
        server_time=payload.get('server_time')
        if isinstance(server_time,bool) or not isinstance(server_time,(int,float)) or not math.isfinite(server_time) or server_time<=0:
            return _unknown_news(source,'NEWS UNKNOWN: calendar server clock is missing')
        server_ms=int(server_time*1000); now_ms=int(time.time()*1000)
        if server_ms>now_ms+60000 or now_ms-server_ms>max(1,NEWS_MAX_AGE)*1000:
            return _unknown_news(source,'NEWS UNKNOWN: calendar server clock is stale')
        generated_ms=_parse_utc_ms(payload.get('generated_at'))
        coverage_from=_parse_utc_ms(payload.get('from')); coverage_to=_parse_utc_ms(payload.get('to'))
        if generated_ms is None or coverage_from is None or coverage_to is None:
            return _unknown_news(source,'NEWS UNKNOWN: calendar timestamps are incomplete')
        if generated_ms>server_ms+60000 or server_ms-generated_ms>max(NEWS_MAX_AGE,960)*1000:
            return _unknown_news(source,'NEWS UNKNOWN: calendar schedule snapshot is stale')
        if coverage_from>server_ms or coverage_to<server_ms+NEWS_BEFORE*1000:
            return _unknown_news(source,'NEWS UNKNOWN: calendar coverage is incomplete')
        verdict={'status':'CLEAR','source':source,'affected_currencies':currencies,
                 'retrieved_at_ms':server_ms,'source_generated_at_ms':generated_ms,
                 'coverage_from_ms':coverage_from,'coverage_to_ms':coverage_to,
                 'max_age_seconds':NEWS_MAX_AGE,'blackout_before_seconds':NEWS_BEFORE,
                 'blackout_after_seconds':NEWS_AFTER}
        active=[]
        for event in payload['events']:
            if not isinstance(event,dict): return _unknown_news(source,'NEWS UNKNOWN: malformed calendar event')
            currency=str(event.get('currency','')).strip().upper()
            impact=str(event.get('impact','')).strip().lower()
            if impact!='high' or currency not in currencies: continue
            # The documented calendar schema omits event.status; absent means still listed as scheduled.
            event_status=str(event.get('status','scheduled')).strip().lower()
            if event_status not in {'scheduled','moved','tentative'}:
                return _unknown_news(source,'NEWS UNKNOWN: unrecognized high-impact event status')
            ts=event.get('ts')
            if isinstance(ts,bool) or not isinstance(ts,(int,float)) or not math.isfinite(ts) or ts<=0:
                return _unknown_news(source,'NEWS UNKNOWN: high-impact event time is missing')
            event_ms=int(ts*1000)
            if event_ms<coverage_from-6*60*60*1000 or event_ms>coverage_to+60000:
                return _unknown_news(source,'NEWS UNKNOWN: event timestamp falls outside declared coverage')
            if event_ms-NEWS_BEFORE*1000<=server_ms<=event_ms+NEWS_AFTER*1000:
                active.append((abs(event_ms-server_ms),event_ms,currency,event_status))
        if active:
            _,event_ms,currency,event_status=min(active)
            verdict.update({'status':'HIGH_IMPACT_WINDOW','event_time_ms':event_ms,
                            'currency':currency,'event_status':event_status})
            _,detail=validate_news_verdict(verdict,symbol,at=server_ms)
            if detail.startswith('NEWS UNKNOWN'): return _unknown_news(source,detail)
            verdict['detail']=detail
        else:
            ok,detail=validate_news_verdict(verdict,symbol,at=server_ms)
            if not ok: return _unknown_news(source,detail)
            verdict['detail']=detail
        return verdict
    except Exception as exc:
        # Diagnostic is limited to the exception type and missing symbol name; no URL/token/body is logged.
        missing_name = getattr(exc, 'name', None) if isinstance(exc, NameError) else None
        diagnostic = type(exc).__name__ + (':' + missing_name if missing_name else '')
        return _unknown_news(source,'NEWS UNKNOWN: calendar provider unavailable or malformed ('+diagnostic+')')

def provider_news(symbol):
    symbol_key=(symbol or '').strip().upper()
    opener=urllib.request.urlopen
    code=getattr(opener,'__code__',None)
    cache_identity=(getattr(code,'co_filename',None),getattr(code,'co_firstlineno',None),getattr(opener,'__qualname__',None))
    key=(NEWS_PROVIDER_URL, symbol_key, cache_identity)
    cached=_NEWS_CACHE.get(key)
    if cached and time.time()-cached[0] <= NEWS_CACHE_TTL:
        return dict(cached[1])
    parsed=urlparse(NEWS_PROVIDER_URL)
    if not NEWS_PROVIDER_URL or parsed.scheme.lower()!='https' or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment or NEWS_BEFORE<0 or NEWS_AFTER<0:
        verdict=_unknown_news('unconfigured','NEWS UNKNOWN: provider is not configured as a credential-free HTTPS endpoint')
        _NEWS_CACHE[key]=(time.time(),verdict); return verdict
    if parsed.hostname.lower().rstrip('.') in {'showmytrades.com','www.showmytrades.com'} and parsed.path.rstrip('/')=='/api/public/calendar/v1':
        verdict=_showmytrades_news(symbol_key); _NEWS_CACHE[key]=(time.time(),dict(verdict)); return verdict
    try:
        q=urllib.request.Request(NEWS_PROVIDER_URL+'?symbol='+quote(symbol_key),headers={'Accept':'application/json','Authorization':'Bearer '+NEWS_PROVIDER_TOKEN} if NEWS_PROVIDER_TOKEN else {'Accept':'application/json'})
        with urllib.request.urlopen(q,timeout=5) as response:
            if response.headers.get_content_type()!='application/json': return _unknown_news('provider','NEWS UNKNOWN: provider returned a non-JSON content type')
            raw=response.read(256*1024+1)
        if len(raw)>256*1024: return _unknown_news('provider','NEWS UNKNOWN: provider response exceeded size limit')
        value=json.loads(raw.decode('utf-8'))
        if not isinstance(value,dict): return _unknown_news('provider','NEWS UNKNOWN: provider schema is invalid')
        ok,detail=validate_news_verdict(value,symbol_key)
        if not ok and value.get('status')=='CLEAR': value['status']='UNKNOWN'
        value['detail']=detail; value['max_age_seconds']=NEWS_MAX_AGE; value['blackout_before_seconds']=NEWS_BEFORE; value['blackout_after_seconds']=NEWS_AFTER
        _NEWS_CACHE[key]=(time.time(),dict(value)); return value
    except Exception: return _unknown_news('unavailable','NEWS UNKNOWN: provider unavailable or malformed')

def auth(header, kind, allow_revoked=False):
    if not header or not header.startswith('Bearer '): raise HTTPException(401,'Bearer token required')
    raw=header[7:]
    if len(raw)>200 or kind not in ('app','terminal'): raise HTTPException(401,'Unauthorized')
    field='app_hash' if kind=='app' else 'terminal_hash'
    wanted=digest(raw)
    revoked=False
    with tx() as c:
        row=c.execute(f'SELECT * FROM pairings WHERE {field}=? LIMIT 1',(wanted,)).fetchone()
        if row is not None and kind=='app' and not allow_revoked:
            revoked=bool(row['revocation_pending'])
    if row is not None and hmac.compare_digest(row[field] or '',wanted):
        if revoked: raise HTTPException(401,'Unauthorized')
        if kind=='app' or (row['consumed'] and row['terminal_hash']):
            return dict(row)
    raise HTTPException(401,'Unauthorized')
def check_json(v, depth=0):
    if depth>8: raise HTTPException(422,'Data nesting exceeds limit')
    if isinstance(v,float) and not math.isfinite(v): raise HTTPException(422,'Non-finite numbers are not allowed')
    if isinstance(v,dict):
        if len(v)>100: raise HTTPException(422,'Too many fields')
        for k,x in v.items():
            if len(str(k))>128: raise HTTPException(422,'Field name too long')
            check_json(x,depth+1)
    elif isinstance(v,list):
        if len(v)>1000: raise HTTPException(422,'Too many list items')
        for x in v: check_json(x,depth+1)

def validate_origin(raw, allow_loopback=False):
    value=(raw or '').strip().rstrip('/')
    try:
        parsed=urlparse(value)
        host=(parsed.hostname or '').lower().rstrip('.')
        port=parsed.port
    except (ValueError, UnicodeError):
        return None
    loopback=host in ('localhost','127.0.0.1','::1')
    placeholder=(host in {'example.com','example.net','testserver','bridge.example','localhost'} or host.endswith(('.example','.localhost','.test','.invalid')) or host.startswith('your-') or host.startswith('placeholder') or 'example' in host)
    if not host or parsed.username or parsed.password or parsed.query or parsed.fragment or parsed.path not in ('','/'):
        return None
    if parsed.scheme=='http':
        if not (allow_loopback and loopback): return None
    elif parsed.scheme!='https' or loopback or placeholder:
        return None
    if port is not None and not (1 <= port <= 65535):
        return None
    host_for_url=host.strip('[]')
    try:
        address=ipaddress.ip_address(host_for_url)
        loopback_dev=allow_loopback and parsed.scheme=='http' and address.is_loopback
        if not loopback_dev and not address.is_global:
            return None
    except ValueError:
        if ':' in host_for_url or all(ch in '0123456789.' for ch in host_for_url):
            return None
    serialized_host=f'[{host_for_url}]' if ':' in host_for_url else host_for_url
    return f'{parsed.scheme}://{serialized_host}' + (f':{port}' if port else '')

def managed_config():
    key=secret_value('CREDENTIALS_FERNET_KEY')
    bootstrap=secret_value('WORKER_BOOTSTRAP_TOKEN') or secret_value('WORKER_TOKEN')
    bridge_url=os.getenv('BRIDGE_BASE_URL','').strip() or os.getenv('BRIDGE_PUBLIC_URL','').strip() or os.getenv('RENDER_EXTERNAL_URL','').strip()
    if not key or len(bootstrap)<32 or len(bootstrap)>512 or not validate_origin(bridge_url, allow_loopback=ALLOW_LOOPBACK):
        raise HTTPException(503, detail={'code':'CONFIGURATION_REQUIRED','message':'Managed execution is not configured'})
    try: return Fernet(key.encode()), ''
    except Exception: raise HTTPException(503, detail={'code':'CONFIGURATION_REQUIRED','message':'Managed execution is not configured'})
def durable_execution_enabled():
    """Require explicit operator confirmation that execution storage survives restarts."""
    return os.getenv('EXECUTION_STORAGE_DURABLE','false').strip().lower() == 'true'

def fetch_mt5_terminal_snapshot(symbol, timeframe, authorization):
    """Build analysis input only from the current, identity-verified MT5 terminal snapshot."""
    terminal = state(authorization)
    if (not terminal.get('terminal_online') or not terminal.get('terminal_connected') or
        not terminal.get('account_identity_verified') or not terminal.get('broker_identity_verified')):
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_NOT_VERIFIED','message':'The selected MT5 account and terminal heartbeat are not verified'})
    observed_ms=int(time.time()*1000)
    def canonical_symbol(value):
        return ''.join(ch for ch in str(value or '').upper() if ch.isalnum())
    requested_key=canonical_symbol(symbol)
    matching_quotes=[q for q in terminal.get('broker_quotes',[])
                     if str(q.get('symbol','')).strip().upper()==symbol]
    if not matching_quotes and requested_key:
        matching_quotes=[q for q in terminal.get('broker_quotes',[])
                         if canonical_symbol(q.get('symbol')).startswith(requested_key)]
    if len(matching_quotes)!=1:
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_QUOTE_UNAVAILABLE','message':'No unique fresh bid/ask for this symbol was reported by the selected MT5 terminal; configure the exact broker symbol if it has a suffix'})
    quote_row=matching_quotes[0]
    terminal_symbol=str(quote_row.get('symbol','')).strip()
    candle_rows=[c for c in terminal.get('broker_candles',[])
                 if str(c.get('symbol','')).strip().upper()==terminal_symbol.upper() and
                    str(c.get('timeframe','')).strip().upper()==timeframe and c.get('complete') is True]
    candle_rows=sorted(candle_rows,key=lambda c:int(c.get('timestamp_ms',0)))[-250:]
    if len(candle_rows)<60:
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_OHLC_UNAVAILABLE','message':'The selected MT5 terminal has not supplied at least 60 closed bars for this symbol and timeframe'})
    try:
        quote=ProviderQuote.model_validate({k:quote_row[k] for k in ('symbol','bid','ask','timestamp_ms')})
        candles=[ProviderCandle.model_validate({k:c[k] for k in ('timestamp_ms','open','high','low','close','volume','complete')}) for c in candle_rows]
    except Exception as error:
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_MARKET_DATA_INVALID','message':'MT5 terminal quote or OHLC data failed validation'}) from error
    asset_class,decimals,max_spread,max_deviation=ANALYSIS_SYMBOL_POLICY[symbol]
    precision=10**(-decimals)
    if any(abs(value-round(value,decimals))>precision/10 for value in (quote.bid,quote.ask)):
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_INVALID_PRECISION','message':'MT5 terminal quote exceeds the instrument precision policy'})
    if quote.ask < quote.bid or quote.ask-quote.bid > max_spread:
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_INVALID_SPREAD','message':'MT5 terminal quote spread is invalid or exceeds policy'})
    if quote.timestamp_ms>observed_ms+ANALYSIS_CLOCK_SKEW_MS or observed_ms-quote.timestamp_ms>ANALYSIS_QUOTE_MAX_AGE_MS:
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_QUOTE_STALE','message':'MT5 terminal quote is stale or future-dated'})
    if any(a.timestamp_ms>=b.timestamp_ms for a,b in zip(candles,candles[1:])):
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_CANDLES_UNORDERED','message':'MT5 terminal OHLC bars are not strictly ordered'})
    interval_ms,max_age_ms=ANALYSIS_TIMEFRAME_POLICY[timeframe]
    latest=candles[-1]
    if latest.timestamp_ms>observed_ms+ANALYSIS_CLOCK_SKEW_MS or observed_ms-latest.timestamp_ms>max_age_ms:
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_CANDLES_STALE','message':'Latest closed MT5 terminal bar is stale'})
    for previous,current in zip(candles,candles[1:]):
        delta=current.timestamp_ms-previous.timestamp_ms
        if delta==interval_ms:
            continue
        weekend_gap=asset_class in ('FOREX','METAL') and 2*86_400_000<=delta<=72*60*60*1000
        if not weekend_gap:
            raise HTTPException(503,detail={'code':'MT5_TERMINAL_CANDLE_GAP','message':'MT5 terminal OHLC has an unexplained session gap'})
    if max(abs(quote.bid-latest.close),abs(quote.ask-latest.close))/latest.close>max_deviation:
        raise HTTPException(503,detail={'code':'MT5_TERMINAL_QUOTE_DEVIATION','message':'Live MT5 bid/ask differs materially from its latest closed broker candle'})
    snapshot=ProviderSnapshot.model_validate({
        'provider_id':'MT5_TERMINAL','symbol':terminal_symbol,'timeframe':timeframe,
        'quote':quote.model_dump(mode='python'),
        'candles':[c.model_dump(mode='python') for c in candles]
    })
    analysis_candles=[AnalysisCandle(timestamp_ms=c.timestamp_ms,open=c.open,high=c.high,low=c.low,
                     close=c.close,volume=c.volume,complete=c.complete,source='MT5_TERMINAL',
                     retrieved_at_ms=observed_ms) for c in snapshot.candles]
    return {'provider_id':'MT5_TERMINAL','observed_ms':observed_ms,'quote':snapshot.quote,
            'candles':analysis_candles,'asset_class':asset_class}

def validate_analysis_snapshot(x, provider):
    server_now_ms=provider['observed_ms']
    timeframe=x.timeframe.strip().upper()
    policy=ANALYSIS_TIMEFRAME_POLICY.get(timeframe)
    if policy is None:
        raise HTTPException(422,'Unsupported timeframe; expected one of M1, M5, M15, M30, H1, H4, D1, W1')
    interval_ms,max_age_ms=policy
    if x.strategy_id not in STRATEGY_RULESETS:
        raise HTTPException(422,'Unsupported strategy ID')
    if provider['asset_class'] not in ANALYSIS_SESSION_POLICY:
        raise HTTPException(422,'Unsupported instrument session metadata')
    return server_now_ms,timeframe,interval_ms,max_age_ms,ANALYSIS_SESSION_POLICY[provider['asset_class']]

def ephemeral_execution_opt_in():
    return (not PUBLIC_EXPOSURE and
            os.getenv('ALLOW_EPHEMERAL_EXECUTION','false').strip().lower()=='true')

def execution_storage_available():
    return durable_execution_enabled() or ephemeral_execution_opt_in()

def require_durable_execution():
    # Render Free uses reset-prone /tmp storage. Permit it only after an explicit
    # owner opt-in, and never when the Bridge is configured for public exposure.
    if not execution_storage_available():
        raise HTTPException(503, detail={'code':'NON_DURABLE_STORAGE','message':'Execution-sensitive operations are disabled on non-durable storage'})

def require_demo_registration_storage(account_mode=None):
    if durable_execution_enabled():
        return
    if PUBLIC_EXPOSURE:
        raise HTTPException(503, detail={'code':'NON_DURABLE_STORAGE','message':'Account registration is disabled on public non-durable storage'})
    if account_mode in (None,'DEMO'):
        enabled=os.getenv('ALLOW_EPHEMERAL_DEMO_REGISTRATION','false').strip().lower()=='true'
    elif account_mode == 'LIVE':
        enabled=os.getenv('ALLOW_EPHEMERAL_LIVE_REGISTRATION','false').strip().lower()=='true'
    else:
        enabled=False
    if not enabled:
        raise HTTPException(503, detail={'code':'NON_DURABLE_STORAGE','message':'Account registration requires durable storage or the matching private ephemeral-registration opt-in'})
def worker_auth(header):
    managed_config()
    if not header or not header.startswith('Bearer '):
        raise HTTPException(401,'Unauthorized')
    presented=header[7:].strip()
    if not presented or len(presented)>512:
        raise HTTPException(401,'Unauthorized')
    with tx(True) as c:
        row=c.execute('SELECT worker_id,status,expires_at FROM worker_identities WHERE token_hash=?',
                      (digest(presented),)).fetchone()
        if row and row['status']=='ACTIVE' and row['expires_at'] > time.time():
            c.execute('UPDATE worker_identities SET last_seen=? WHERE worker_id=?',(time.time(),row['worker_id']))
            return {'worker_id':row['worker_id'],'token':presented}
    # Test fixtures may opt into the legacy shared token. Production deployments
    # must provision named worker identities and leave this disabled.
    legacy=os.getenv('WORKER_TOKEN','')
    if os.getenv('ALLOW_LEGACY_WORKER_TOKEN','false').lower()=='true' and legacy and hmac.compare_digest(presented,legacy):
        return {'worker_id':None,'token':presented}
    raise HTTPException(401,'Unauthorized')

def require_worker_identity(context, worker_id):
    if context.get('worker_id') is not None and not hmac.compare_digest(context['worker_id'],worker_id):
        raise HTTPException(403, detail={'code':'WORKER_IDENTITY_MISMATCH','message':'Worker credential is not authorized for this worker'})

def operator_auth(header):
    bootstrap=secret_value('WORKER_BOOTSTRAP_TOKEN')
    if not bootstrap or not header or not header.startswith('Bearer ') or not hmac.compare_digest(header[7:].strip(),bootstrap):
        raise HTTPException(401,'Unauthorized')
def fresh_heartbeat(p):
    if not p or not p['heartbeat']: return None
    try:
        b=json.loads(p['heartbeat']); dt=datetime.fromisoformat(b['timestamp'].replace('Z','+00:00'))
        return b if 0 <= (now()-dt.astimezone(timezone.utc)).total_seconds() <= STALE else None
    except Exception: return None

def terminal_identity_matches(p, account_mode, beat):
    try:
        claimed=json.loads(p['account']) if p and p['account'] else {}
        actual=beat.get('account') if beat else None
        return bool(account_mode in ('DEMO','LIVE') and isinstance(actual,dict) and
                    all(actual.get(k)==claimed.get(k) for k in ('login','server','company','currency','account_mode')) and
                    actual.get('account_mode')==account_mode)
    except Exception: return False

def execution_state_eligible(beat):
    return bool(beat and beat.get('state') in ('READY','RUNNING','PAUSED','STOPPED'))

def live_risk_controls(beat):
    """Derive LIVE risk evidence only from the current authenticated MT5 EA heartbeat."""
    config = beat.get('configuration') if isinstance(beat, dict) else None
    if not isinstance(config, dict):
        config = {}

    risk = config.get('risk_percent')
    daily_limit = config.get('max_daily_loss_percent')
    concurrent = config.get('max_concurrent_positions')
    daily_status = str(config.get('daily_risk_status', 'UNKNOWN')).upper()
    daily_used = config.get('daily_loss_used_percent')

    def finite_number(value):
        return (isinstance(value, (int, float)) and not isinstance(value, bool)
                and math.isfinite(float(value)))

    risk_valid = finite_number(risk) and 0.0 < float(risk) <= 0.5  # locked spec
    daily_limit_valid = finite_number(daily_limit) and 0.0 < float(daily_limit) <= 1.0  # locked spec
    concurrent_valid = (isinstance(concurrent, int) and not isinstance(concurrent, bool)
                        and 1 <= concurrent <= 2)
    risk_caps_clear = risk_valid and daily_limit_valid and concurrent_valid

    daily_used_valid = finite_number(daily_used) and 0.0 <= float(daily_used) < 100.0
    daily_status_clear = daily_status in ('NORMAL', 'WARNING_80', 'WARNING_90')
    daily_loss_clear = daily_status_clear and daily_used_valid

    reasons = []
    if not risk_valid:
        reasons.append('TRADE_RISK_PERCENT_MISSING_OR_ABOVE_0_5_PERCENT')
    if not daily_limit_valid:
        reasons.append('DAILY_LOSS_CAP_MISSING_OR_ABOVE_1_PERCENT')
    if not concurrent_valid:
        reasons.append('MAX_CONCURRENT_POSITIONS_MISSING_OR_ABOVE_2')
    if not daily_status_clear:
        reasons.append('DAILY_RISK_STATUS_NOT_CLEAR')
    if not daily_used_valid:
        reasons.append('DAILY_LOSS_USAGE_MISSING_INVALID_OR_BREACHED')

    return {
        'source': 'authenticated_mt5_ea_heartbeat',
        'observed_at': beat.get('timestamp') if isinstance(beat, dict) else None,
        'risk_percent': float(risk) if risk_valid else None,
        'max_daily_loss_percent': float(daily_limit) if daily_limit_valid else None,
        'max_concurrent_positions': concurrent if concurrent_valid else None,
        'daily_risk_status': daily_status,
        'daily_loss_used_percent': float(daily_used) if finite_number(daily_used) else None,
        'daily_loss_clear': daily_loss_clear,
        'risk_caps_clear': risk_caps_clear,
        'authorized': daily_loss_clear and risk_caps_clear,
        'reasons': reasons,
    }


def require_live_risk_evidence(beat):
    evidence = live_risk_controls(beat)
    if not evidence['authorized']:
        raise HTTPException(409, detail={
            'code': 'LIVE_RISK_EVIDENCE_INVALID',
            'message': 'Fresh EA daily-risk telemetry and conservative risk caps are required for LIVE authorization',
            'daily_loss_clear': evidence['daily_loss_clear'],
            'risk_caps_clear': evidence['risk_caps_clear'],
            'reasons': evidence['reasons'],
        })
    return evidence

def live_authorization_valid(p, managed, beat, now_epoch=None):
    """LIVE is authorized by one explicit confirmation bound to the active REAL MT5 login."""
    now_epoch = time.time() if now_epoch is None else now_epoch
    if not p or not managed or managed['revoked'] or managed['access_type'] != 'MASTER':
        return False
    if managed['account_mode'] != 'LIVE' or not beat:
        return False
    if not execution_state_eligible(beat) or not beat.get('terminal_connected') or not beat.get('trade_allowed'):
        return False
    if not terminal_identity_matches(p, 'LIVE', beat):
        return False
    account = beat.get('account') or {}
    return bool(
        p['live_authorized_until'] is not None
        and p['live_authorized_until'] > now_epoch
        and p['live_authorized_login'] == account.get('login')
        and p['live_authorized_server'] == account.get('server')
        and account.get('account_mode') == 'LIVE'
    )


def _management_step_up_claims(assertion):
    if not MANAGEMENT_STEP_UP_PUBLIC_KEY:
        raise HTTPException(503,detail={'code':'STEP_UP_NOT_CONFIGURED','message':'Management step-up verification is not configured'})
    try:
        claims=jwt.decode(
            assertion, MANAGEMENT_STEP_UP_PUBLIC_KEY, algorithms=['EdDSA'],
            audience=MANAGEMENT_STEP_UP_AUDIENCE, issuer=MANAGEMENT_STEP_UP_ISSUER,
            options={'require':['iss','aud','sub','tenant_id','sid','jti','iat','exp','pairing_id','challenge_id',
                                'typed_confirmation','broker_brand','login','server','account_mode',
                                'credential_generation']},
            leeway=10,
        )
    except Exception as exc:
        raise HTTPException(401,detail={'code':'STEP_UP_INVALID','message':'Signed management step-up assertion is invalid'}) from exc
    if not isinstance(claims,dict) or claims['account_mode']!='LIVE' or claims['tenant_id'] != claims['sub']:
        raise HTTPException(401,detail={'code':'STEP_UP_INVALID','message':'Signed management step-up assertion is invalid'})
    return claims

def _issuer_character_diagnostics(value):
    """Describe issuer text exactly without exposing a token or signing material."""
    if not isinstance(value, str):
        return {
            'type': type(value).__name__,
            'length': None,
            'codepoints': [],
            'codepoints_truncated': False,
            'ascii_repr': ascii(value)[:520],
        }
    return {
        'type': 'str',
        'length': len(value),
        'codepoints': [f'U+{ord(character):04X}' for character in value[:256]],
        'codepoints_truncated': len(value) > 256,
        'ascii_repr': ascii(value)[:520],
    }


def _management_identity_invalid(reason_code, exception_type='', failure_field=None, diagnostics=None):
    # Log only bounded claim/config diagnostics. Never log a JWT, signature,
    # private key, or any identity credential.
    diagnostics=diagnostics or {}
    expected_issuer=diagnostics.get('expected_issuer')
    received_issuer=diagnostics.get('received_issuer')
    expected_chars=_issuer_character_diagnostics(expected_issuer)
    received_chars=_issuer_character_diagnostics(received_issuer)
    logging.getLogger('destinedfx.bridge.auth').warning(
        'Management identity rejected: reason=%s exception=%s field=%s '
        'expected_issuer=%s expected_length=%s expected_codepoints=%s '
        'received_issuer=%s received_length=%s received_codepoints=%s',
        reason_code, exception_type or 'none', failure_field or 'none',
        expected_chars['ascii_repr'], expected_chars['length'], expected_chars['codepoints'],
        received_chars['ascii_repr'], received_chars['length'], received_chars['codepoints'],
    )
    detail={
        'code':'MANAGEMENT_IDENTITY_INVALID',
        'message':'Signed management identity assertion is invalid',
        'reason_code':reason_code,
    }
    if failure_field:
        detail['failure_field']=failure_field
    if 'expected_issuer' in diagnostics:
        detail['expected_issuer']=expected_issuer
        detail['received_issuer']=received_issuer
        detail['expected_issuer_ascii_repr']=expected_chars['ascii_repr']
        detail['received_issuer_ascii_repr']=received_chars['ascii_repr']
        detail['expected_issuer_type']=expected_chars['type']
        detail['received_issuer_type']=received_chars['type']
        detail['expected_issuer_length']=expected_chars['length']
        detail['received_issuer_length']=received_chars['length']
        detail['expected_issuer_codepoints']=expected_chars['codepoints']
        detail['received_issuer_codepoints']=received_chars['codepoints']
        detail['expected_issuer_codepoints_truncated']=expected_chars['codepoints_truncated']
        detail['received_issuer_codepoints_truncated']=received_chars['codepoints_truncated']
    raise HTTPException(401,detail=detail)

def _management_identity_claims(assertion):
    if not MANAGEMENT_STEP_UP_PUBLIC_KEY:
        raise HTTPException(503,detail={'code':'MANAGEMENT_IDENTITY_NOT_CONFIGURED','message':'Management identity verification is not configured'})
    try:
        claims=jwt.decode(
            assertion, MANAGEMENT_STEP_UP_PUBLIC_KEY, algorithms=['EdDSA'],
            audience=MANAGEMENT_STEP_UP_AUDIENCE, issuer=MANAGEMENT_STEP_UP_ISSUER,
            options={'require':['iss','aud','sub','tenant_id','sid','jti','iat','exp','purpose']},
            leeway=10,
        )
    except Exception as exc:
        exception_type=type(exc).__name__
        reason_codes={
            'InvalidSignatureError':'SIGNATURE_INVALID_OR_KEY_MISMATCH',
            'InvalidAudienceError':'AUDIENCE_MISMATCH',
            'InvalidIssuerError':'ISSUER_MISMATCH',
            'ExpiredSignatureError':'TOKEN_EXPIRED',
            'ImmatureSignatureError':'TOKEN_NOT_YET_VALID',
            'InvalidIssuedAtError':'IAT_INVALID_OR_FUTURE',
            'MissingRequiredClaimError':'REQUIRED_CLAIM_MISSING',
            'DecodeError':'JWT_DECODE_ERROR',
        }
        missing_claim=getattr(exc,'claim',None) if exception_type=='MissingRequiredClaimError' else None
        diagnostics=None
        if exception_type=='InvalidIssuerError':
            try:
                unverified=jwt.decode(assertion,options={'verify_signature':False})
                received_issuer=unverified.get('iss') if isinstance(unverified,dict) else None
            except Exception:
                received_issuer=None
            diagnostics={
                'expected_issuer':MANAGEMENT_STEP_UP_ISSUER,
                'received_issuer':received_issuer,
            }
        _management_identity_invalid(
            reason_codes.get(exception_type,'JWT_VALIDATION_FAILED'),
            exception_type,
            missing_claim if isinstance(missing_claim,str) else None,
            diagnostics,
        )
    if not isinstance(claims,dict):
        _management_identity_invalid('JWT_PAYLOAD_NOT_OBJECT')
    if claims.get('purpose') != 'bridge_pairing':
        _management_identity_invalid('PURPOSE_MISMATCH')
    if claims.get('tenant_id') != claims.get('sub'):
        _management_identity_invalid('TENANT_SUBJECT_MISMATCH')
    return claims

def _current_ready_context(p, expected_mode):
    with tx() as c:
        managed=c.execute('SELECT * FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
        job=c.execute("SELECT * FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1",(p['id'],)).fetchone()
        worker=c.execute('SELECT * FROM worker_identities WHERE worker_id=?',
                         (job['worker_id'],)).fetchone() if job and job['worker_id'] else None
    beat=fresh_heartbeat(p)
    if (not managed or managed['revoked'] or managed['account_mode']!=expected_mode or
        not job or job['status']!='READY' or not worker or worker['status']!='ACTIVE' or
        worker['expires_at']<=time.time() or not beat or not execution_state_eligible(beat) or
        not beat.get('terminal_connected') or not terminal_identity_matches(p,expected_mode,beat)):
        raise HTTPException(409,detail={'code':'ACCOUNT_EVIDENCE_NOT_READY','message':'Fresh authenticated account, worker and terminal evidence is required'})
    if expected_mode=='LIVE' and not beat.get('trade_allowed'):
        raise HTTPException(409,detail={'code':'LIVE_TERMINAL_PERMISSION_NOT_READY','message':'The authenticated REAL MT5 terminal must report trade permission'})
    return managed,job,worker,beat

def _verified_live_demo_association(p, link, live_managed, live_beat, now_epoch=None):
    """Validate separately paired DEMO and LIVE accounts under the same signed management tenant."""
    now_epoch = time.time() if now_epoch is None else now_epoch
    if not p or not p['owner_subject'] or not p['owner_tenant']:
        raise HTTPException(409,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED','message':'The LIVE pairing must have a verified management identity'})
    if not link or not link['demo_pairing_id']:
        raise HTTPException(409,detail={'code':'DEMO_PROFILE_ASSOCIATION_REQUIRED','message':'A separately paired, accepted DEMO profile must be associated'})
    live_account=live_beat.get('account') or {}
    if any((
        link['broker_brand'] != live_managed['broker_brand'],
        link['login'] != live_account.get('login'),
        link['server'] != live_account.get('server'),
        link['credential_generation'] != live_managed['credential_generation'],
        not live_managed['credential_generation'],
    )):
        raise HTTPException(409,detail={'code':'LIVE_PROFILE_CHANGED','message':'The LIVE account or credential generation changed; associate it again'})
    with tx() as c:
        demo_pair=c.execute('SELECT * FROM pairings WHERE id=?',(link['demo_pairing_id'],)).fetchone()
        acceptance=c.execute(
            'SELECT * FROM demo_acceptances WHERE id=? AND pairing_id=? AND revoked=0 AND expires_at>?',
            (link['demo_acceptance_id'],link['demo_pairing_id'],now_epoch)
        ).fetchone()
    if not demo_pair or not demo_pair['consumed'] or not acceptance:
        raise HTTPException(409,detail={'code':'DEMO_ACCEPTANCE_INVALID','message':'The selected DEMO pairing or server acceptance is unavailable'})
    if (not demo_pair['owner_subject'] or not demo_pair['owner_tenant'] or
        demo_pair['owner_subject'] != p['owner_subject'] or demo_pair['owner_tenant'] != p['owner_tenant']):
        raise HTTPException(403,detail={'code':'DEMO_PROFILE_TENANT_MISMATCH','message':'The DEMO and LIVE profiles must belong to the same authenticated management tenant'})
    demo_managed,demo_job,demo_worker,demo_beat=_current_ready_context(dict(demo_pair),'DEMO')
    demo_account=demo_beat.get('account') or {}
    if (demo_managed['access_type'] != 'MASTER' or
        demo_managed['broker_brand'] != live_managed['broker_brand'] or
        acceptance['broker_brand'] != live_managed['broker_brand'] or
        acceptance['account_mode'] != 'DEMO' or
        not re.fullmatch(r'[0-9a-fA-F]{64}',acceptance['pass_evidence_digest'] or '') or
        not demo_managed['credential_generation'] or
        acceptance['credential_generation'] != demo_managed['credential_generation'] or
        acceptance['worker_id'] != demo_job['worker_id'] or
        acceptance['worker_generation'] != demo_worker['generation'] or
        acceptance['host_generation'] != HOST_GENERATION or
        any(acceptance[k] != demo_account.get(k) for k in ('login','server','company','currency')) or
        not heartbeat_news_clear(demo_beat)):
        raise HTTPException(409,detail={'code':'DEMO_PROFILE_CHANGED','message':'The accepted DEMO profile no longer matches its current account, PASS evidence, credentials, worker, host or news evidence'})
    return acceptance,demo_managed,demo_pair

def verified_terminal_pairing_exists():
    """Require a real fresh EA heartbeat and a worker-owned READY job."""
    with tx() as c:
        rows=c.execute('''SELECT p.*,m.account_mode,m.broker_brand,m.server_enc,m.access_type,j.status AS job_status
                          FROM pairings p
                          JOIN managed_accounts m ON m.pairing_id=p.id
                          JOIN worker_jobs j ON j.pairing_id=p.id
                          WHERE p.consumed=1 AND m.revoked=0 AND m.account_mode IN ('DEMO','LIVE')
                            AND j.status='READY'
                          ORDER BY j.created DESC''').fetchall()
    for row in rows:
        beat=fresh_heartbeat(row)
        if not beat or not beat.get('terminal_connected') or not execution_state_eligible(beat):
            continue
        if row['access_type']=='MASTER' and not beat.get('trade_allowed'):
            continue
        if not terminal_identity_matches(row,row['account_mode'],beat):
            continue
        try:
            fernet,_=managed_config()
            expected_server=fernet.decrypt(row['server_enc']).decode()
        except Exception:
            continue
        account=beat.get('account') or {}
        if not broker_server_matches(row['broker_brand'],expected_server,account.get('server')):
            continue
        if not broker_company_matches(row['broker_brand'],account.get('company')):
            continue
        return True
    return False

UINT64_MAX=18446744073709551615
DESTRUCTIVE_ACTIONS={'CANCEL_PENDING_SELECTED','CANCEL_EA_PENDING','CLOSE_POSITION_SELECTED','CLOSE_ALL'}
OPENING_ACTIONS={'PLACE_MARKET_ORDER'}
POSITION_MANAGEMENT_ACTIONS={'TIGHTEN_POSITION_SL'}

def canonical_ticket(value):
    if not isinstance(value,str) or not value or len(value)>20 or not value.isascii() or not value.isdecimal() or value.startswith('0'):
        raise HTTPException(422,'ticket must be a canonical positive uint64 decimal string')
    number=int(value)
    if number<1 or number>UINT64_MAX: raise HTTPException(422,'ticket must be a canonical positive uint64 decimal string')
    return value

def snapshot_ticket(value):
    if isinstance(value,bool): return None
    if isinstance(value,int): number=value
    elif isinstance(value,str) and value.isascii() and value.isdecimal() and not value.startswith('0'):
        try: number=int(value)
        except ValueError: return None
    else: return None
    return str(number) if 1<=number<=UINT64_MAX else None

def destructive_context(p):
    linux_host_report()
    with tx() as c:
        managed=c.execute('SELECT access_type,revoked,account_mode,broker_brand,server_enc,credential_generation FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
        job=c.execute("SELECT status,worker_id FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1",(p['id'],)).fetchone()
    beat=fresh_heartbeat(p)
    if (not managed or managed['revoked'] or managed['access_type']!='MASTER' or managed['account_mode'] not in ('DEMO','LIVE')
        or not p['consumed'] or not beat or not beat.get('terminal_connected') or not beat.get('trade_allowed') or not terminal_identity_matches(p,managed['account_mode'],beat)
        or not job or job['status']!='READY'):
        raise HTTPException(409,'Destructive action requires an active MASTER profile and a fresh authenticated matching terminal and ready worker')
    return managed,beat

UNRESOLVED_TERMINAL_TRADE_STATES = frozenset({
    'SUBMISSION_INTENT',
    'SUBMISSION_UNKNOWN',
    'UNKNOWN_REQUIRES_RECONCILIATION',
    'ORDER_SUBMITTED',
    'PARTIALLY_FILLED',
    'FILLED',
    'FILLED_POSITION_NOT_FOUND',
    'POSITION_RECONCILED_SLTP_UNVERIFIED',
    'POSITION_SL_MODIFY_INTENT',
})


def require_terminal_trade_outcome_resolved(beat):
    signal=beat.get('last_signal')
    if not isinstance(signal,dict):
        return
    execution_state=str(signal.get('execution_state') or '').strip().upper()
    if execution_state in UNRESOLVED_TERMINAL_TRADE_STATES:
        raise HTTPException(409,detail={
            'code':'TERMINAL_TRADE_OUTCOME_UNRESOLVED',
            'message':f'MT5 reports {execution_state}; new orders and position edits are blocked until the existing broker result is reconciled',
        })


def reconcile_command_items(c,pairing_id,beat,heartbeat_seq):
    orders={snapshot_ticket(x.get('ticket')):x.get('remaining_volume') for x in beat.get('active_orders',[]) if isinstance(x,dict)}
    positions={snapshot_ticket(x.get('position_id')):x.get('volume') for x in beat.get('open_positions',[]) if isinstance(x,dict)}
    cancelled={normalized for ticket in beat.get('cancelled_order_tickets',[]) if (normalized:=snapshot_ticket(ticket))}
    closed_positions={snapshot_ticket(x.get('position_id')) for x in beat.get('closed_deals',[]) if isinstance(x,dict)}
    rows=c.execute('''SELECT i.*,cmd.pairing_id,cmd.action FROM command_items i JOIN commands cmd ON cmd.id=i.command_id
                      WHERE cmd.pairing_id=? AND i.operational_status IN ('PENDING','PARTIAL') AND i.ack_status IN ('APPLIED','UNKNOWN')
                      AND i.ack_heartbeat_seq IS NOT NULL AND i.ack_heartbeat_seq<?''',(pairing_id,heartbeat_seq)).fetchall()
    for item in rows:
        remaining=orders.get(item['ticket']) if item['target_kind']=='ORDER' else positions.get(item['target_id'])
        still_present=remaining is not None
        explicit_cancel=item['target_kind']=='ORDER' and item['ticket'] in cancelled
        explicit_close=item['target_kind']=='POSITION' and item['target_id'] in closed_positions
        if item['target_kind']=='ORDER':
            proof=explicit_cancel or item['ack_status']=='APPLIED'
        else:
            proof=explicit_close if item['ack_status']=='UNKNOWN' else True
        if not still_present and proof:
            c.execute("UPDATE command_items SET operational_status='CONFIRMED',remaining_volume=0 WHERE command_id=? AND ticket=?",(item['command_id'],item['ticket']))
        elif still_present:
            partial=float(remaining)<float(item['target_volume'])-1e-9
            c.execute('UPDATE command_items SET operational_status=?,remaining_volume=? WHERE command_id=? AND ticket=?',
                      ('PARTIAL' if partial else 'PENDING',float(remaining),item['command_id'],item['ticket']))

def heartbeat_news_clear(beat, symbols=None):
    verdict=beat.get('news_verdict') if isinstance(beat,dict) else None
    if not isinstance(verdict,dict) or str(verdict.get('status','')).upper()!='CLEAR': return False
    ok,_=validate_news_verdict(verdict, (symbols or [None])[0] if symbols else None)
    return ok


def resolve_start_news_symbols(config, beat):
    symbols=config.get('symbols',[]) if isinstance(config,dict) else []
    if isinstance(symbols,list) and any(str(item).strip().upper()=='AUTO' for item in symbols):
        runtime=beat.get('configuration') if isinstance(beat,dict) else {}
        actual=runtime.get('symbols') if isinstance(runtime,dict) else None
        resolved=[str(item) for item in actual if isinstance(item,str) and item.strip()] if isinstance(actual,list) else []
        return resolved if resolved else None
    return symbols if isinstance(symbols,list) else []


def demo_soak_account_digest(account):
    identity={key:str((account or {}).get(key) or '') for key in ('login','server','company','currency','account_mode')}
    raw=json.dumps(identity,sort_keys=True,separators=(',',':'))
    return hashlib.sha256(raw.encode('utf-8')).hexdigest()


def record_demo_soak_heartbeat(c,p,managed,job,worker,payload,received,day_utc):
    """Accumulate server-observed, identity-bound daily evidence from a fresh EA heartbeat."""
    configuration=payload.get('configuration') if isinstance(payload.get('configuration'),dict) else {}
    instance_id=configuration.get('ea_instance_id')
    started_at_ms=configuration.get('ea_started_at_ms')
    if (not isinstance(instance_id,str) or not 8<=len(instance_id)<=128 or
        any(ord(ch)<32 or ord(ch)==127 for ch in instance_id) or
        isinstance(started_at_ms,bool) or not isinstance(started_at_ms,(int,float)) or
        not math.isfinite(float(started_at_ms)) or started_at_ms<=0 or started_at_ms>received*1000+60000):
        return
    account_digest=demo_soak_account_digest(payload.get('account') or {})
    worker_id=str(job['worker_id'] or '')
    worker_generation=int(worker['generation'])
    credential_generation=str(managed['credential_generation'] or '')
    host_generation=HOST_GENERATION
    if not (worker_id and credential_generation and host_generation):
        return
    risk_clear=bool(live_risk_controls(payload).get('authorized'))
    news_clear=bool(heartbeat_news_clear(payload))
    snapshots_reconciled=all(isinstance(payload.get(key),list) for key in ('open_positions','active_orders','closed_deals'))
    existing=c.execute('SELECT * FROM demo_soak_daily WHERE pairing_id=? AND day_utc=?',(p['id'],day_utc)).fetchone()
    if existing:
        identity_matches=(existing['account_digest']==account_digest and existing['credential_generation']==credential_generation and
            existing['worker_id']==worker_id and existing['worker_generation']==worker_generation and existing['host_generation']==host_generation)
        if not identity_matches or existing['invalid']:
            c.execute('UPDATE demo_soak_daily SET invalid=1,last_seen=? WHERE pairing_id=? AND day_utc=?',(received,p['id'],day_utc))
            return
        try:
            instance_ids=json.loads(existing['ea_instance_ids'])
            if not isinstance(instance_ids,list) or not all(isinstance(value,str) for value in instance_ids):
                raise ValueError('invalid EA instance list')
        except (TypeError,ValueError,json.JSONDecodeError):
            c.execute('UPDATE demo_soak_daily SET invalid=1,last_seen=? WHERE pairing_id=? AND day_utc=?',(received,p['id'],day_utc))
            return
        if instance_id not in instance_ids:
            instance_ids.append(instance_id)
        c.execute('''UPDATE demo_soak_daily SET last_seen=?,heartbeat_count=heartbeat_count+1,
                     risk_clear_count=risk_clear_count+?,news_clear_count=news_clear_count+?,
                     reconciliation_count=reconciliation_count+?,ea_instance_ids=?
                     WHERE pairing_id=? AND day_utc=?''',
                  (received,int(risk_clear),int(news_clear),int(snapshots_reconciled),
                   json.dumps(instance_ids,separators=(',',':')),p['id'],day_utc))
    else:
        c.execute('''INSERT INTO demo_soak_daily(
                     pairing_id,day_utc,first_seen,last_seen,heartbeat_count,risk_clear_count,
                     news_clear_count,reconciliation_count,ea_instance_ids,account_digest,
                     credential_generation,worker_id,worker_generation,host_generation,invalid
                     ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)''',
                  (p['id'],day_utc,received,received,1,int(risk_clear),int(news_clear),
                   int(snapshots_reconciled),json.dumps([instance_id],separators=(',',':')),
                   account_digest,credential_generation,worker_id,worker_generation,host_generation))


@app.post('/v1/app/login',status_code=202)
@app.post('/v1/app/managed-account',status_code=202)
def managed_account(request:Request, x:ManagedAccount, authorization:str|None=Header(default=None),
                    x_management_identity:str|None=Header(default=None)):
    require_demo_registration_storage(x.account_mode)
    # In Linux host mode, accept enrolment only after the root host agent has
    # verified that isolated per-pairing Unix/Wine/X11 slots can be provisioned.
    # The password remains encrypted at rest and is withheld from the worker until
    # that particular pairing/job submits valid root-verified slot evidence.
    if LINUX_HOST_MODE:
        host=linux_host_report()
        isolation=linux_slot_isolation(host)
        if isolation.get('enabled') is not True or isolation.get('ready') is not True:
            raise HTTPException(503,detail={'code':'PER_USER_TERMINAL_ISOLATION_REQUIRED','message':'Root host agent has not verified isolated per-user terminal slot capacity'})
        # One root-attested per-pairing terminal slot is required for DEMO or REAL.
        # The authenticated broker account mode and the explicit REAL confirmation control LIVE.
        if x.account_mode == 'LIVE':
            maximum=isolation.get('max_slots')
            active=isolation.get('active_slots',0)
            required_slots = 1
            if (not isinstance(maximum,int) or isinstance(maximum,bool) or maximum < required_slots or
                    not isinstance(active,int) or isinstance(active,bool) or active >= maximum):
                code = 'LIVE_TERMINAL_SLOT_NOT_READY'
                message = 'One isolated MT5 terminal slot must be available for this REAL account'
                raise HTTPException(409,detail={'code':code,'message':message,'active_slots':active if isinstance(active,int) and not isinstance(active,bool) else 0,'max_slots':maximum if isinstance(maximum,int) and not isinstance(maximum,bool) else 0})
    p=auth(authorization,'app')
    if not x_management_identity:
        # A Lightning Studio pairing token is issued by the host itself
        # (/v1/pairing/auto), so the authenticated app token is the owner proof.
        # Codespaces/public deployments still require a signed management identity.
        if not is_lightning_request(request):
            raise HTTPException(401,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED','message':'Re-authenticate to the DestinedFX management account before registering broker credentials'})
    else:
        identity=_management_identity_claims(x_management_identity)
        if (not p['owner_subject'] or not p['owner_tenant'] or
            identity['sub']!=p['owner_subject'] or identity['tenant_id']!=p['owner_tenant']):
            raise HTTPException(403,detail={'code':'MANAGEMENT_IDENTITY_MISMATCH','message':'The current management user does not own this account pairing'})
    fernet,worker_secret=managed_config()
    if not x.consent or x.access_type not in ('MASTER','INVESTOR') or x.account_mode not in (None,'DEMO','LIVE') or not x.login.isdigit() or not 1 <= len(x.login) <= 20 or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,127}',x.server) or any(ord(ch)<32 or ord(ch)==127 for ch in x.password): raise HTTPException(422,'Consent, account number, exact server name, account mode, and valid access_type are required')
    brand=x.broker_brand.strip().upper()
    if brand not in ('FBS','EXNESS','ICMARKETS','HFM','DERIV','XS'): raise HTTPException(422,'A verified supported broker brand is required; UNKNOWN profiles must be revoked and re-enrolled')
    # Platform gate before catalogue seeding, credential checks or storage:
    # terminal is MT5 (Wine); an MT4-only server (e.g. FBS-Real-5) can never
    # sign in to it. Exact error, password neither stored nor sent onward.
    if is_mt4_only_server(brand,x.server):
        _mt5_kind='demo' if (x.account_mode or '').upper()=='DEMO' else 'live'
        raise HTTPException(422,detail={'code':'PLATFORM_MT4_UNSUPPORTED','message':f'{x.server} is an MT4 server and the DestinedFX terminal is MT5; an MT4 account cannot sign in here. Use an MT5 {_mt5_kind} account and its exact server. Password was not stored or sent.'})
    # Mode gate, both ways, before catalogue seeding/credential storage:
    # a Demo/Trial server under LIVE (or Real/Live server under DEMO)
    # can never sign in as the selected mode.
    if mode_mismatch(x.server, x.account_mode or ''):
        _selected=(x.account_mode or '').upper()
        raise HTTPException(422,detail={'code':'ACCOUNT_MODE_SERVER_MISMATCH','message':f'{x.server} is not a {_selected} server. Select the matching Demo/Live mode, or use the exact {_selected} server from your broker account. Password was not stored or sent.'})
    evidence=x.cost_evidence.strip()
    if any(ord(ch)<32 or ord(ch)==127 for ch in evidence): raise HTTPException(422,'Cost evidence reference must not contain control characters')
    if x.cost_model not in ('OBSERVED_ROUND_TURN','CONFIGURED_ROUND_TURN','CONFIGURED_PER_SIDE','ZERO_COMMISSION_SPREAD_ONLY'): raise HTTPException(422,'Invalid transaction cost model')
    if x.cost_model=='OBSERVED_ROUND_TURN':
        if x.commission_per_lot!=0 or evidence: raise HTTPException(422,'Observed round-turn mode must not include a configured commission or evidence reference')
    elif x.cost_model=='ZERO_COMMISSION_SPREAD_ONLY':
        if x.commission_per_lot!=0 or len(evidence)<8: raise HTTPException(422,'Zero-commission mode requires a zero commission value and an official broker pricing evidence reference')
    elif x.commission_per_lot<=0 or len(evidence)<8:
        raise HTTPException(422,'Configured commission models require a finite positive account-currency amount per standard lot and a broker evidence reference')
    attestation=None
    isolation_pending=False
    if x.isolation_attestation_id:
        with tx() as c:
            attestation=c.execute('SELECT * FROM worker_attestations WHERE id=? AND pairing_id=? AND used=0',
                                  (x.isolation_attestation_id,p['id'])).fetchone()
        if not attestation:
            raise HTTPException(503,detail={'code':'PER_USER_TERMINAL_ISOLATION_REQUIRED','message':'Isolation attestation is missing, consumed or not bound to this pairing'})
        if attestation['expires_at'] <= time.time() or attestation['issued_at'] > time.time()+30:
            raise HTTPException(503,detail={'code':'PER_USER_TERMINAL_ISOLATION_REQUIRED','message':'Isolation attestation is stale or has an invalid issue time'})
        if any((
            attestation['broker_brand'] != brand,
            attestation['login'] != x.login,
            attestation['server'] != x.server,
            attestation['account_mode'] != (x.account_mode or ''),
        )):
            raise HTTPException(503,detail={'code':'PER_USER_TERMINAL_ISOLATION_REQUIRED','message':'Isolation attestation does not match the selected account'})
    elif not _isolation_evidence_verified():
        isolation_pending=True
    # In-app catalogue parity: seed the merged server list ourselves
    # before the sign-in attempt, so FBS (and every broker) signs in
    # from the app alone -- no upload, no manual file, no password resend.
    seed_result=_ensure_catalogue_seed('login')
    _claim_pre,_prof_pre=_file_claim_match(brand,x.account_mode or '',x.login,x.server)
    if _claim_pre:
        _candidates=_host_credential_candidates(brand,x.account_mode or '',x.login,x.server)
        if _candidates:
            _source=None
            if any(secrets.compare_digest(stored,x.password) for _path,stored in _candidates):
                _source='host_secret'
            else:
                _stored_pw=_stored_managed_password(p['id'],brand,x.account_mode or '',x.login,x.server,fernet)
                if _stored_pw is not None and secrets.compare_digest(_stored_pw,x.password):
                    _source='stored_managed'
            print(f"LOGIN_CHECK broker={brand} mode={x.account_mode or ''} "
                  f"candidates={len(_candidates)} result={_source or 'mismatch'}",flush=True)
            if _source is None:
                raise HTTPException(401,detail={'code':'WRONG_CREDENTIALS','message':'Password not matched for this account'})
            _heal_host_credential_files(_candidates,x.login,x.server,x.password)
            _persist_verified_managed_password(p['id'],brand,x.account_mode or '',x.login,x.server,x.password,fernet)
    with tx(True) as c:
        active_job=c.execute(
            """SELECT id,status FROM worker_jobs
               WHERE pairing_id=? AND kind='PROVISION'
                 AND status IN ('QUEUED','AWAITING_ATTESTATION','LEASED','PROVISIONING','AUTHENTICATING','READY')
               ORDER BY created DESC LIMIT 1""",
            (p['id'],)
        ).fetchone()
        if active_job:
            raise HTTPException(409,detail={
                'code':'PAIRING_TERMINAL_ALREADY_ACTIVE',
                'message':'This broker pairing already has a queued, provisioning or active terminal. Revoke and confirm cleanup before registering it again.',
            })
        # A pairing may transition from DEMO to LIVE only after the DEMO acceptance
        # is recorded; the active managed profile remains the single current execution
        # profile while the acceptance/link preserve the prior profile identity.
        # Re-enrolling a profile invalidates its prior acceptance, cross-profile links and LIVE challenges.
        c.execute("""UPDATE pairings SET live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL
                     WHERE id=? OR id IN (SELECT pairing_id FROM live_profile_links WHERE demo_pairing_id=?)""",(p['id'],p['id']))
        c.execute('UPDATE live_profile_links SET revoked=1 WHERE pairing_id=? OR demo_pairing_id=?',(p['id'],p['id']))
        c.execute('UPDATE demo_acceptances SET revoked=1 WHERE pairing_id=?',(p['id'],))
        c.execute('UPDATE live_challenges SET used=1 WHERE pairing_id=? OR demo_pairing_id=?',(p['id'],p['id']))
        pairing_code=secrets.token_urlsafe(18); job_id=str(uuid.uuid4()); t=time.time()
        values=(fernet.encrypt(x.login.encode()).decode(),fernet.encrypt(x.server.encode()).decode(),fernet.encrypt(x.password.encode()).decode(),x.access_type,x.account_mode or 'UNVERIFIED',brand,x.cost_model,float(x.commission_per_lot),evidence,x.credential_generation,p['id'])
        if c.execute('SELECT 1 FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone():
            c.execute('''UPDATE managed_accounts SET login_enc=?,server_enc=?,password_enc=?,access_type=?,
                         revoked=0,account_mode=?,broker_brand=?,cost_model=?,commission_per_lot=?,
                         cost_evidence=?,credential_generation=? WHERE pairing_id=?''',values)
        else:
            c.execute('INSERT INTO managed_accounts(pairing_id,login_enc,server_enc,password_enc,access_type,revoked,account_mode,broker_brand,cost_model,commission_per_lot,cost_evidence,credential_generation) VALUES(?,?,?,?,?,0,?,?,?,?,?,?)',(p['id'],*values[:-1]))
        c.execute('UPDATE pairings SET code_hash=?,expires=?,consumed=0,terminal_hash=NULL,terminal_id=NULL,instance_id=NULL,account=NULL,heartbeat=NULL,live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL WHERE id=?',(digest(pairing_code),t+CONNECT_JOB_TTL_SECONDS,p['id']))
        _claim,_prof=_file_claim_match(brand,x.account_mode or '',x.login,x.server)
        _job_status='READY' if _claim else ('QUEUED' if attestation or _isolation_evidence_verified() else 'AWAITING_ATTESTATION')
        if _claim: isolation_pending=False
        c.execute("INSERT INTO worker_jobs(id,pairing_id,kind,status,created,requested_account_mode) VALUES(?,?,'PROVISION',?,?,?)",
                  (job_id, p['id'], _job_status, t, x.account_mode))
        if attestation:
            updated=c.execute("UPDATE worker_attestations SET used=1,job_id=? WHERE id=? AND used=0",
                              (job_id,attestation['id']))
            if updated.rowcount != 1:
                raise HTTPException(409,'Isolation attestation was consumed concurrently')
    # Additive only: surface the seed outcome (bounded code, no paths)
    # instead of log-only, so a refused seed is visible to the app when
    # sign-in then fails server-not-found. Existing keys unchanged.
    return {'job_id':job_id,'status':'READY' if _claim else ('AWAITING_WORKER_ATTESTATION' if isolation_pending else 'QUEUED'),
            'catalogue_seed':{'installed':bool(seed_result.get('installed')),
                              'already_installed':bool(seed_result.get('already_installed')),
                              'reason':str(seed_result.get('reason') or '')[:64]}}


@app.post('/v1/operator/workers',status_code=201)
def provision_worker(x:WorkerProvision, authorization:str|None=Header(default=None)):
    require_durable_execution()
    operator_auth(authorization)
    worker_token=f'{x.worker_id}.{secrets.token_urlsafe(48)}'
    now_epoch=time.time()
    with tx(True) as c:
        if c.execute('SELECT 1 FROM worker_identities WHERE worker_id=?',(x.worker_id,)).fetchone():
            raise HTTPException(409,detail={'code':'WORKER_EXISTS','message':'Worker identity already exists'})
        c.execute('INSERT INTO worker_identities(worker_id,token_hash,created,expires_at) VALUES(?,?,?,?)',
                  (x.worker_id,digest(worker_token),now_epoch,now_epoch+x.expires_in_seconds))
    return {'worker_id':x.worker_id,'credential':worker_token,'expires_at':now_epoch+x.expires_in_seconds}

@app.post('/v1/operator/workers/{worker_id}/rotate')
def rotate_worker(worker_id:str, x:WorkerProvision|None=None, authorization:str|None=Header(default=None)):
    require_durable_execution()
    operator_auth(authorization)
    expires_in=x.expires_in_seconds if x else 86400
    worker_token=f'{worker_id}.{secrets.token_urlsafe(48)}'
    now_epoch=time.time()
    with tx(True) as c:
        row=c.execute('SELECT generation FROM worker_identities WHERE worker_id=?',(worker_id,)).fetchone()
        if not row: raise HTTPException(404,'Worker identity not found')
        c.execute('UPDATE worker_identities SET token_hash=?,status="ACTIVE",expires_at=?,last_seen=NULL,generation=? WHERE worker_id=?',
                  (digest(worker_token),now_epoch+expires_in,row['generation']+1,worker_id))
    return {'worker_id':worker_id,'credential':worker_token,'expires_at':now_epoch+expires_in}

@app.post('/v1/operator/workers/{worker_id}/revoke')
def revoke_worker(worker_id:str, authorization:str|None=Header(default=None)):
    require_durable_execution()
    operator_auth(authorization)
    with tx(True) as c:
        updated=c.execute('UPDATE worker_identities SET status="REVOKED" WHERE worker_id=?',(worker_id,))
        if updated.rowcount != 1: raise HTTPException(404,'Worker identity not found')
        c.execute("UPDATE worker_jobs SET status='REVOKED',lease_until=NULL WHERE worker_id=? AND status IN ('LEASED','PROVISIONING','AUTHENTICATING','READY')",(worker_id,))
    return {'worker_id':worker_id,'status':'REVOKED'}

@app.get('/v1/operator/workers/{worker_id}')
def worker_identity_status(worker_id:str, authorization:str|None=Header(default=None)):
    require_durable_execution()
    operator_auth(authorization)
    with tx(True) as c:
        row=c.execute('SELECT worker_id,status,created,expires_at,last_seen,generation FROM worker_identities WHERE worker_id=?',
                      (worker_id,)).fetchone()
    if not row:
        raise HTTPException(404,'Worker identity not found')
    return dict(row)

@app.get('/v1/worker/identity')
def worker_identity(authorization:str|None=Header(default=None)):
    require_durable_execution()
    worker=worker_auth(authorization)
    if worker['worker_id'] is None:
        raise HTTPException(403, detail={'code':'NAMED_WORKER_REQUIRED','message':'A named worker credential is required'})
    with tx(True) as c:
        row=c.execute('SELECT worker_id,status,expires_at,generation FROM worker_identities WHERE worker_id=?',
                      (worker['worker_id'],)).fetchone()
    if not row or row['status'] != 'ACTIVE' or row['expires_at'] <= time.time():
        raise HTTPException(401,'Unauthorized')
    return dict(row)

@app.post('/v1/worker/attestations',status_code=201)
def worker_attestation(x:WorkerAttestation, authorization:str|None=Header(default=None)):
    require_durable_execution()
    worker=worker_auth(authorization)
    require_worker_identity(worker,x.worker_id)
    worker_secret=worker['token']
    evidence=x.model_dump()
    if not hmac.compare_digest(x.signature,_attestation_signature(worker_secret,evidence)):
        raise HTTPException(401,'Invalid worker attestation signature')
    now_epoch=time.time()
    if x.issued_at > now_epoch + 30 or x.expires_at <= now_epoch or x.expires_at > now_epoch + 900:
        raise HTTPException(422,'Worker attestation expiry is invalid')
    if x.host_generation != HOST_GENERATION:
        raise HTTPException(409,detail={'code':'HOST_GENERATION_MISMATCH','message':'Worker attestation belongs to a different host generation'})
    with tx(True) as c:
        if not c.execute('SELECT 1 FROM pairings WHERE id=? AND expires>?',(x.pairing_id,now_epoch)).fetchone():
            raise HTTPException(404,'Pairing not found or expired')
        if c.execute('SELECT 1 FROM worker_attestations WHERE nonce=?',(x.nonce,)).fetchone():
            raise HTTPException(409,'Worker attestation nonce was already used')
        c.execute('''INSERT INTO worker_attestations
            (id,pairing_id,worker_id,slot_id,linux_uid,wine_prefix,terminal_path,process_identity,ea_identity,
             broker_brand,login,server,account_mode,host_generation,issued_at,expires_at,nonce,signature)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)''',
            (str(uuid.uuid4()),x.pairing_id,x.worker_id,x.slot_id,x.linux_uid,x.wine_prefix,x.terminal_path,
             x.process_identity,x.ea_identity,x.broker_brand.upper(),x.login,x.server,x.account_mode,
             x.host_generation,x.issued_at,x.expires_at,x.nonce,x.signature))
        row=c.execute('SELECT id FROM worker_attestations WHERE nonce=?',(x.nonce,)).fetchone()
    return {'attestation_id':row['id'],'status':'AVAILABLE','expires_at':x.expires_at}

@app.post('/v1/worker/attestations/finalize')
def worker_attestation_finalize(x:WorkerAttestationFinalize, authorization:str|None=Header(default=None)):
    require_durable_execution()
    worker=worker_auth(authorization)
    require_worker_identity(worker,x.worker_id)
    evidence=x.model_dump(exclude_unset=True)
    if not hmac.compare_digest(x.signature,_attestation_signature(worker['token'],evidence)):
        raise HTTPException(401,'Invalid worker attestation finalization signature')
    with tx() as c:
        row=c.execute('SELECT * FROM worker_attestations WHERE id=? AND worker_id=? AND used=1',
                      (x.attestation_id,x.worker_id)).fetchone()
    if not row:
        raise HTTPException(404,'Worker attestation not found')
    if row['expires_at'] <= time.time():
        raise HTTPException(409,'Worker attestation expired')
    if LINUX_HOST_MODE:
        if x.pid is None or x.process_start_ticks is None or x.terminal_path != row['terminal_path']:
            raise HTTPException(409,'Finalized terminal does not match its reserved Linux slot')
        verify_linux_job_process(row,x.pid,x.process_start_ticks)
    with tx(True) as c:
        updated=c.execute('''UPDATE worker_attestations
                             SET terminal_path=?,process_identity=?,ea_identity=?,
                                 process_pid=?,process_start_ticks=?,finalized=1
                             WHERE id=? AND worker_id=? AND used=1 AND finalized=0''',
                          (x.terminal_path,x.process_identity,x.ea_identity,x.pid,x.process_start_ticks,
                           x.attestation_id,x.worker_id))
        if updated.rowcount != 1:
            raise HTTPException(409,'Worker attestation was already finalized')
    return {'attestation_id':x.attestation_id,'status':'FINALIZED'}


@app.post('/v1/worker/jobs/claim')
def worker_claim(x:WorkerClaim, authorization:str|None=Header(default=None)):
    require_durable_execution()
    worker=worker_auth(authorization)
    require_worker_identity(worker,x.worker_id)
    fernet,_=managed_config(); worker_secret=worker['token']; t=time.time()
    draining=host_lifecycle_state(t)['host_shutdown_pending']
    if draining:
        queue_host_expiry_safety_stops(t)
    with tx(True) as c:
        leased_provisions=c.execute(
            "SELECT COUNT(*) FROM worker_jobs WHERE worker_id=? AND kind='PROVISION' AND status IN ('LEASED','PROVISIONING','AUTHENTICATING') AND lease_until>=?",
            (x.worker_id,t)
        ).fetchone()[0]
        shutdown_prepared=_host_stop_prepared(c)
        # Keep the worker draining queued revocations while a host shutdown is
        # prepared, but never lease a new DEMO provisioning job.
        at_capacity = shutdown_prepared or x.pause_provisioning or x.active_terminals >= x.max_terminals or leased_provisions >= x.max_terminals
        if at_capacity or draining:
            r=c.execute("SELECT * FROM worker_jobs WHERE kind='REVOKE' AND (status='QUEUED' OR (status IN ('LEASED','PROVISIONING','AUTHENTICATING') AND lease_until<?)) ORDER BY created LIMIT 1",(t,)).fetchone()
        else:
            r=c.execute("SELECT * FROM worker_jobs WHERE status IN ('QUEUED','AWAITING_ATTESTATION') OR (status IN ('LEASED','PROVISIONING','AUTHENTICATING') AND lease_until<?) ORDER BY created LIMIT 1",(t,)).fetchone()
        if not r: return {'job':None}
        if r['kind']=='REVOKE':
            c.execute("UPDATE worker_jobs SET status='LEASED',worker_id=?,lease_until=?,lease_started=? WHERE id=?",(x.worker_id,t+120,t,r['id']))
            return {'job_id':r['id'],'kind':'REVOKE','pairing_id':r['pairing_id'],'worker_id':x.worker_id}
        p=c.execute('SELECT * FROM pairings WHERE id=?',(r['pairing_id'],)).fetchone()
        m=c.execute('SELECT * FROM managed_accounts WHERE pairing_id=? AND revoked=0',(r['pairing_id'],)).fetchone()
        if not p or not m:
            c.execute("UPDATE worker_jobs SET status='FAILED',error_code='ACCOUNT_REVOKED',error_message='Account was revoked before provisioning' WHERE id=?",(r['id'],))
            return {'job':None}
        if r['status']=='AWAITING_ATTESTATION' and not x.attestation and not _isolation_evidence_verified():
            account_identity={'account_mode':r['requested_account_mode'] or 'UNVERIFIED','broker_brand':m['broker_brand']}
            account_identity['login']=fernet.decrypt(m['login_enc'].encode()).decode()
            account_identity['server']=fernet.decrypt(m['server_enc'].encode()).decode()
            return {'status':'ATTESTATION_REQUIRED','job_id':r['id'],'pairing_id':r['pairing_id'],
                    'worker_id':x.worker_id,'host_generation':HOST_GENERATION,'account_identity':account_identity}
        if x.attestation and not _isolation_evidence_verified():
            try:
                submitted=WorkerAttestation.model_validate(x.attestation)
            except ValidationError:
                raise HTTPException(422,'Invalid worker attestation')
            evidence=submitted.model_dump(exclude_unset=True)
            if not hmac.compare_digest(submitted.signature,_attestation_signature(worker_secret,evidence)):
                raise HTTPException(401,'Invalid worker attestation signature')
            if submitted.pairing_id != r['pairing_id'] or submitted.worker_id != x.worker_id:
                raise HTTPException(409,'Worker attestation is not bound to this job and worker')
            if submitted.host_generation != HOST_GENERATION or submitted.expires_at <= t or submitted.issued_at > t+30:
                raise HTTPException(409,'Worker attestation is stale or belongs to another host generation')
            expected_login=fernet.decrypt(m['login_enc'].encode()).decode()
            expected_server=fernet.decrypt(m['server_enc'].encode()).decode()
            if any((submitted.login != expected_login,submitted.server != expected_server,
                    submitted.broker_brand != m['broker_brand'],submitted.account_mode != (r['requested_account_mode'] or ''))):
                raise HTTPException(409,'Worker attestation does not match the registered account')
            if LINUX_HOST_MODE:
                required=(submitted.job_id,submitted.linux_user,submitted.slot_root,submitted.terminal_home,
                          submitted.xauthority,submitted.display,submitted.xvfb_pid,submitted.xvfb_start_ticks)
                if submitted.job_id != r['id'] or any(value is None for value in required):
                    raise HTTPException(409,'Linux slot reservation is incomplete or not bound to this job')
                if not re.fullmatch(r'dfxslot_[0-9a-f]{16}',submitted.linux_user or ''):
                    raise HTTPException(422,'Linux slot user identity is invalid')
                occupied=c.execute(
                    """SELECT 1 FROM worker_attestations a
                       JOIN worker_jobs j ON j.id=a.job_id
                       WHERE a.host_generation=? AND a.pairing_id<>?
                         AND (a.linux_uid=? OR a.linux_user=? OR a.wine_prefix=? OR a.terminal_path=? OR a.display=?)
                         AND j.status IN ('LEASED','PROVISIONING','AUTHENTICATING','READY')
                       LIMIT 1""",
                    (HOST_GENERATION,submitted.pairing_id,submitted.linux_uid,submitted.linux_user,
                     submitted.wine_prefix,submitted.terminal_path,submitted.display),
                ).fetchone()
                if occupied:
                    raise HTTPException(409,'Linux UID, display or terminal path is already assigned to another active pairing')
                host_agent_slot_request('/internal/slot/reservation',submitted.model_dump(exclude_unset=True))
            attestation_id=str(uuid.uuid4())
            c.execute('''INSERT INTO worker_attestations
                (id,pairing_id,worker_id,slot_id,linux_uid,wine_prefix,terminal_path,process_identity,ea_identity,
                 broker_brand,login,server,account_mode,host_generation,issued_at,expires_at,nonce,signature,used,job_id,
                 linux_user,slot_root,terminal_home,xauthority,display,xvfb_pid,xvfb_start_ticks)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,?,?,?,?,?,?,?)''',
                (attestation_id,submitted.pairing_id,submitted.worker_id,submitted.slot_id,submitted.linux_uid,
                 submitted.wine_prefix,submitted.terminal_path,submitted.process_identity,submitted.ea_identity,
                 submitted.broker_brand,submitted.login,submitted.server,submitted.account_mode,
                 submitted.host_generation,submitted.issued_at,submitted.expires_at,submitted.nonce,
                 submitted.signature,r['id'],submitted.linux_user,submitted.slot_root,submitted.terminal_home,
                 submitted.xauthority,submitted.display,submitted.xvfb_pid,submitted.xvfb_start_ticks))
        c.execute("UPDATE worker_jobs SET status='LEASED',worker_id=?,lease_until=?,lease_started=? WHERE id=?",(x.worker_id,t+120,t,r['id']))
        attestation=c.execute('SELECT * FROM worker_attestations WHERE job_id=? AND worker_id=? AND used=1',(r['id'],x.worker_id)).fetchone()
        if (not attestation or attestation['expires_at'] < t) and not _isolation_evidence_verified():
            c.execute("UPDATE worker_jobs SET status='FAILED',error_code='PER_USER_TERMINAL_ISOLATION_REQUIRED',error_message='Fresh slot isolation evidence is required' WHERE id=?",(r['id'],))
            return {'job':None}
        account={k:fernet.decrypt(m[k+'_enc'].encode()).decode() for k in ('login','server','password')}
        account['access_type']=m['access_type']; account['account_mode']=m['account_mode']; account['broker_brand']=m['broker_brand']
        account['cost_model']=m['cost_model']; account['commission_per_lot']=float(m['commission_per_lot']); account['cost_evidence']=m['cost_evidence']
        try:
            claimed_account=json.loads(p['account']) if p['account'] else {}
            for key in ('company','currency'):
                if isinstance(claimed_account.get(key),str) and claimed_account[key]: account[key]=claimed_account[key]
        except (TypeError,ValueError):
            pass
        code=secrets.token_urlsafe(18)
        c.execute('UPDATE pairings SET code_hash=?,expires=? WHERE id=?',(digest(code),t+CONNECT_JOB_TTL_SECONDS,r['pairing_id']))
        bridge_url=os.getenv('BRIDGE_BASE_URL','').strip() or os.getenv('BRIDGE_PUBLIC_URL','').strip() or os.getenv('RENDER_EXTERNAL_URL','').strip()
        return {'job_id':r['id'],'kind':'PROVISION','worker_id':x.worker_id,'pairing_id':r['pairing_id'],
                'pairing_code':code,'bridge_url':bridge_url,'account':account,
                'isolation_evidence':dict(attestation) if attestation else None}


@app.patch('/v1/worker/jobs/{job_id}')
def worker_update(job_id:str,x:WorkerUpdate,authorization:str|None=Header(default=None)):
    require_durable_execution()
    worker=worker_auth(authorization)
    require_worker_identity(worker,x.worker_id)
    if x.status not in ('PROVISIONING','AUTHENTICATING','READY','FAILED','REVOKED'): raise HTTPException(422,'Invalid provisioning status')
    code=(x.error_code or '')[:64]
    safe_messages={'terminal_auth_failed':'Terminal authentication failed','bridge_unavailable':'Bridge unavailable','terminal_launch_failed':'Terminal launch failed','WRONG_CREDENTIALS':'Terminal rejected the supplied credentials','INVALID_ACCOUNT':'The broker rejected the account number','ACCOUNT_OR_SERVER_MISMATCH':'Terminal account or server did not match the requested identity','NO_CONNECTION':'Terminal could not connect to the broker','SERVER_NOT_FOUND':'Terminal could not find the requested server','ACCOUNT_DISABLED':'Broker reported the account as disabled','TERMINAL_VERSION_UNSUPPORTED':'The terminal or broker version is unsupported','LOGIN_FAILED_UNCLASSIFIED':'Terminal login failed for an unclassified reason; review current terminal logs','TERMINAL_LAUNCH_FAILED':'Terminal launch or service control failed','TERMINAL_OWNERSHIP_UNVERIFIED':'Terminal could not be stopped; operator review is required','REVOKE_PROCESS_NOT_TERMINATED':'Terminal could not be stopped during account revocation','TERMINAL_BUSY':'The terminal already has an active account job','TERMINAL_OFFLINE':'Terminal is offline','EA_OFFLINE':'DestinedFX EA is offline','ALGO_TRADING_DISABLED':'Algorithmic trading is disabled in the terminal','WEBREQUEST_NOT_ALLOWED':'Terminal WebRequest allowlist is not configured','REVOKE_PROCESS_ID_MISMATCH':'Terminal process identity could not be verified','REVOKE_PROCESS_ID_MISSING':'Terminal process identity is missing','REVOKE_MARKER_NOT_FOUND':'Terminal ownership marker was not found; operator review is required','REVOKE_CLEANUP_FAILED':'Terminal cleanup could not be verified','ACCOUNT_REVOKED':'Account was revoked before provisioning','ACCOUNT_MODE_UNVERIFIED':'The terminal could not verify whether this account is DEMO or LIVE','PLATFORM_MT4_UNSUPPORTED':'MT4 account cannot sign in to the MT5 terminal; use an MT5 account and its exact server'}
    journal_codes={'WRONG_CREDENTIALS','INVALID_ACCOUNT','NO_CONNECTION','SERVER_NOT_FOUND','ACCOUNT_DISABLED','TERMINAL_VERSION_UNSUPPORTED','LOGIN_FAILED_UNCLASSIFIED'}
    supplied_reason=re.sub(r'\\s+',' ',''.join(ch if ch.isprintable() else ' ' for ch in (x.error_message or ''))).strip()
    message=supplied_reason[:160] if code in journal_codes and supplied_reason else safe_messages.get(code,'')
    with tx(True) as c:
        r=c.execute('SELECT * FROM worker_jobs WHERE id=?',(job_id,)).fetchone()
        if not r: raise HTTPException(404,'Job not found')
        if r['worker_id']!=x.worker_id: raise HTTPException(403,'Worker does not own this job lease')
        if r['lease_until'] is None or r['lease_until']<time.time(): raise HTTPException(409,'Worker job lease expired; reclaim the job before continuing')
        if r['kind']=='REVOKE' and x.status not in ('REVOKED','FAILED'): raise HTTPException(422,'Revocation job must be acknowledged as REVOKED or FAILED')
        if r['kind']!='REVOKE' and x.status=='REVOKED': raise HTTPException(422,'Only a revocation job can be marked REVOKED')
        # Linux isolated-slot workers may receive FAILED from a terminal observer
        # and then attach the exact per-slot journal reason. Permit only an
        # owner-worker, same-state FAILED update while its lease is still valid.
        if r['status']=='FAILED' and x.status=='FAILED':
            if code and code in journal_codes and message:
                c.execute('UPDATE worker_jobs SET error_code=?,error_message=? WHERE id=?',
                          (code, message[:160], job_id))
            return {'updated':True}
        if x.status=='READY' and not _isolation_evidence_verified():
            evidence=c.execute('SELECT * FROM worker_attestations WHERE job_id=? AND worker_id=? AND used=1',(job_id,x.worker_id)).fetchone()
            if not evidence or not evidence['finalized']:
                raise HTTPException(409,'Finalized worker isolation evidence is required before READY')
            if LINUX_HOST_MODE:
                verify_linux_job_process(evidence)
        if r['status']=='READY' and x.status in ('PROVISIONING','AUTHENTICATING'): return {'updated':True}
        if r['status'] not in ('LEASED','PROVISIONING','AUTHENTICATING'): raise HTTPException(409,'Job is not active')
        lease=time.time()+120 if x.status in ('PROVISIONING','AUTHENTICATING','LEASED') else r['lease_until']
        c.execute('UPDATE worker_jobs SET status=?,lease_until=?,error_code=?,error_message=? WHERE id=?',(x.status,lease,code or None,message or None,job_id))
        if r['kind']=='REVOKE' and x.status=='REVOKED':
            # Release the old provision job only after the worker confirms that
            # this pairing's isolated terminal and Unix identity were removed.
            c.execute(
                """UPDATE worker_jobs SET status='REVOKED',lease_until=NULL
                   WHERE pairing_id=? AND kind='PROVISION'
                     AND status IN ('QUEUED','AWAITING_ATTESTATION','LEASED','PROVISIONING','AUTHENTICATING','READY')""",
                (r['pairing_id'],)
            )
    return {'updated':True}


@app.get('/v1/worker/jobs/{job_id}/status')
def worker_job_status(job_id:str,worker_id:str=Query(min_length=1,max_length=128),authorization:str|None=Header(default=None)):
    require_durable_execution()
    worker=worker_auth(authorization)
    require_worker_identity(worker,worker_id)
    with tx(True) as c:
        job=c.execute('SELECT * FROM worker_jobs WHERE id=?',(job_id,)).fetchone()
        if not job: raise HTTPException(404,'Job not found')
        if job['worker_id']!=worker_id: raise HTTPException(403,'Worker does not own this job lease')
        t=time.time()
        if job['lease_until'] is None or job['lease_until']<t: raise HTTPException(409,'Worker job lease expired; reclaim the job before continuing')
        if job['status'] in ('LEASED','PROVISIONING','AUTHENTICATING'):
            c.execute('UPDATE worker_jobs SET lease_until=? WHERE id=?',(t+120,job_id))
            job=c.execute('SELECT * FROM worker_jobs WHERE id=?',(job_id,)).fetchone()
        pairing=c.execute('SELECT * FROM pairings WHERE id=?',(job['pairing_id'],)).fetchone()
        managed=c.execute('SELECT access_type,revoked,account_mode FROM managed_accounts WHERE pairing_id=?',(job['pairing_id'],)).fetchone()
        if job['kind']=='PROVISION' and job['status']=='READY' and managed and not managed['revoked']:
            beat=fresh_heartbeat(pairing)
            valid=bool(execution_state_eligible(beat) and beat.get('terminal_connected') and managed['account_mode'] in ('DEMO','LIVE') and terminal_identity_matches(pairing,managed['account_mode'],beat) and (managed['access_type']=='INVESTOR' or beat.get('trade_allowed')))
            if valid and not _isolation_evidence_verified():
                evidence=c.execute('SELECT * FROM worker_attestations WHERE job_id=? AND worker_id=? AND used=1 AND finalized=1',(job_id,worker_id)).fetchone()
                try:
                    if not evidence: raise HTTPException(409,'Finalized isolation evidence is unavailable')
                    verify_linux_job_process(evidence)
                except HTTPException:
                    valid=False
            if valid:
                c.execute('UPDATE worker_jobs SET lease_until=?,stale_since=NULL,recovery_deadline=NULL,error_code=NULL,error_message=NULL WHERE id=?',(t+120,job_id))
            else:
                c.execute("UPDATE worker_jobs SET status='AUTHENTICATING',lease_until=?,stale_since=COALESCE(stale_since,?),recovery_deadline=COALESCE(recovery_deadline,?),error_code='TERMINAL_HEARTBEAT_STALE',error_message='Fresh authenticated isolated terminal heartbeat is required' WHERE id=?",(t+120,t,t+RECOVERY_GRACE,job_id))
            job=c.execute('SELECT * FROM worker_jobs WHERE id=?',(job_id,)).fetchone()
        if job['kind']=='PROVISION' and job['status'] in ('PROVISIONING','AUTHENTICATING') and managed and not managed['revoked']:
            beat=fresh_heartbeat(pairing)
            valid=bool(execution_state_eligible(beat) and beat.get('terminal_connected') and managed['account_mode'] in ('DEMO','LIVE') and terminal_identity_matches(pairing,managed['account_mode'],beat) and (managed['access_type']=='INVESTOR' or beat.get('trade_allowed')))
            if valid and not _isolation_evidence_verified():
                evidence=c.execute('SELECT * FROM worker_attestations WHERE job_id=? AND worker_id=? AND used=1 AND finalized=1',(job_id,worker_id)).fetchone()
                try:
                    if not evidence: raise HTTPException(409,'Finalized isolation evidence is unavailable')
                    verify_linux_job_process(evidence)
                except HTTPException:
                    valid=False
            if valid:
                c.execute("UPDATE worker_jobs SET status='READY',stale_since=NULL,recovery_deadline=NULL,error_code=NULL,error_message=NULL WHERE id=?",(job_id,))
                job=c.execute('SELECT * FROM worker_jobs WHERE id=?',(job_id,)).fetchone()
            elif job['stale_since'] is not None and t > (job['recovery_deadline'] or t):
                c.execute("UPDATE worker_jobs SET status='FAILED',error_code='TERMINAL_HEARTBEAT_RECOVERY_EXHAUSTED',error_message='Terminal heartbeat recovery grace period expired' WHERE id=?",(job_id,))
                job=c.execute('SELECT * FROM worker_jobs WHERE id=?',(job_id,)).fetchone()
            elif job['stale_since'] is None and t-(job['lease_started'] if job['lease_started'] else job['created'])>300:
                c.execute("UPDATE worker_jobs SET status='FAILED',error_code='TERMINAL_AUTH_TIMEOUT',error_message='Terminal did not authenticate in time' WHERE id=?",(job_id,))
                job=c.execute('SELECT * FROM worker_jobs WHERE id=?',(job_id,)).fetchone()
    return {'job_id':job_id,'kind':job['kind'],'status':job['status'],'error_code':job['error_code'],'error_message':job['error_message']}


@app.get('/health/live')
def live_health(): return {'status':'ok','bridge_role':BRIDGE_ROLE}
_active_mt5_status = {'broker_login': False, 'proven': False, 'login': '', 'server': '', 'account_mode': ''}


def wine_status():
    """Files-only Wine prefix truth. Never runs wineboot (health must stay fast)."""
    prefix = Path(os.getenv('WINEPREFIX') or (Path.home() / '.wine'))
    syswow = prefix / 'drive_c' / 'windows' / 'syswow64' / 'kernel32.dll'
    system32 = prefix / 'drive_c' / 'windows' / 'system32' / 'kernel32.dll'
    system_reg = prefix / 'system.reg'

    def nonempty(path):
        try:
            return path.is_file() and path.stat().st_size > 0
        except OSError:
            return False

    present = prefix.is_dir()
    wine32 = nonempty(syswow)
    win64 = nonempty(system32)
    reg = system_reg.is_file()
    problems = []
    if not present:
        problems.append('the Wine prefix folder is missing')
    elif not wine32:
        problems.append('the Wine prefix is broken: syswow64/kernel32.dll is missing or empty (error c0000135)')
    if present and not win64:
        problems.append('the Wine prefix is broken: system32/kernel32.dll is missing or empty')
    if present and not reg:
        problems.append('the Wine prefix is missing system.reg')
    version = ''
    try:
        result = subprocess.run(['wine', '--version'], capture_output=True, text=True, timeout=2)
        version = (result.stdout or result.stderr or '').strip()
    except Exception:
        pass
    staging = (prefix / '.wine-staging').is_file() or 'staging' in version.lower()
    running = False
    try:
        running = subprocess.run(['pgrep', '-f', 'terminal64.exe'], capture_output=True, timeout=2).returncode == 0
    except Exception:
        pass
    return {
        'prefix': str(prefix),
        'prefix_present': present,
        'prefix_configured': present and wine32 and win64 and reg,
        'wine32_present': wine32,
        'system32_present': win64,
        'system_reg_present': reg,
        'prefix_problem': '; '.join(problems),
        'wine_version': version,
        'wine_staging': staging,
        'display': os.getenv('DISPLAY', ''),
        'terminal_running': running,
        'terminal64_running': running,
    }


def _read_mt5_log(path):
    """MT5 logs are UTF-16LE (every ASCII byte followed by NUL), not UTF-8.

    Read bytes, decode UTF-16LE when NULs/BOM are present, otherwise UTF-8.
    Strip any remaining NULs before regex/grep.
    """
    raw = path.read_bytes()
    if raw.startswith(b'\xff\xfe') or b'\x00' in raw[:200]:
        text = raw.decode('utf-16le', errors='ignore')
    else:
        text = raw.decode('utf-8', errors='ignore')
    return text.replace('\x00', '')


def mt5_log_proof():
    """Prove the terminal login from the real MT5 log, not from the EA heartbeat.

    This Studio writes C:\\Program\\logs\\<date>.log. The old /health used only
    _active_mt5_status, so it said false while the terminal was authorized.
    """
    prefix = Path(os.getenv('WINEPREFIX') or (Path.home() / '.wine'))
    files = []
    for pattern in (
        'drive_c/Program/logs/*.log',
        'drive_c/Program Files/*/logs/*.log',
        'drive_c/users/*/AppData/Roaming/MetaQuotes/Terminal/*/logs/*.log',
    ):
        files.extend(prefix.glob(pattern))
    def _mtime(path):
        try:
            return path.stat().st_mtime
        except OSError:
            return 0
    for path in sorted(set(files), key=_mtime, reverse=True):
        try:
            text = _read_mt5_log(path)[-600_000:]
        except OSError:
            continue
        lines = text.splitlines()
        for line in reversed(lines):
            match = re.search(r"Network\s+'(\d{4,})':\s+authorized on\s+([^\s]+)", line, re.I)
            if not match:
                continue
            login, server = match.group(1), match.group(2)
            sync = next((row.strip() for row in lines
                         if login in row and 'terminal synchronized' in row.lower()), '')
            trade = next((row.strip() for row in lines
                          if login in row and 'trading has been enabled' in row.lower()), '')
            if not sync or not trade:
                continue
            low = f'{server} {trade}'.lower()
            mode = 'DEMO' if ('demo' in low or 'trial' in low) else (
                'LIVE' if ('live' in low or 'real' in low) else '')
            return {
                'broker_login': True, 'proven': True,
                'login': login, 'server': server, 'account_mode': mode,
                'proof': line.strip()[:240],
                'sync': sync[:240], 'trade': trade[:240],
                'log': str(path),
            }
    return {'broker_login': False, 'proven': False, 'login': '', 'server': '', 'account_mode': ''}


def mt5_status_for_health():
    global _active_mt5_status
    active = dict(_active_mt5_status)
    if active.get('proven') and active.get('login'):
        return active
    proof = mt5_log_proof()
    if proof.get('proven'):
        _active_mt5_status = proof
        return proof
    return active


def _public_mt5_status():
    # /health is unauthenticated on the public Funnel route: prove the
    # terminal is authorized without publishing the full MT5 login or the
    # raw log lines / filesystem path that contain it. The exact login stays
    # on authenticated surfaces (/mt5/status, /v1/app/state) and in the
    # internal discovery-registration payload.
    status=mt5_status_for_health()
    login=str(status.get('login') or '')
    return {
        'broker_login': bool(status.get('broker_login')),
        'proven': bool(status.get('proven')),
        'login': ('***'+login[-3:]) if len(login)>3 else ('***' if login else ''),
        'server': str(status.get('server') or ''),
        'account_mode': str(status.get('account_mode') or ''),
    }

@app.get('/health')
def health():
    lease=main_bridge_lease_status()
    return {
        'status':'ok','health_schema':2,'bridge_role':BRIDGE_ROLE,
        'mt5_status': {'broker_login': _public_mt5_status()},
        'wine_status': wine_status(),
        'live_execution_configured':LIVE_EXECUTION_CONFIGURED,
        'live_execution_enabled':live_execution_enabled(),
        'main_lease_status':lease['status'],'last_main_heartbeat':lease['last_heartbeat'],
        'host_profile':HOST_PROFILE,'public_exposure':PUBLIC_EXPOSURE,
        # The mobile app compares this non-secret value with the URL host before saving it.
        'expected_forwarded_host':EXPECTED_PUBLIC_HOST if PUBLIC_EXPOSURE else '',
        'idle_timeout_seconds':HOST_IDLE_TIMEOUT_SECONDS,
        'auto_sleep_idle_seconds':max(120,min(86400,int(os.getenv('DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS','1200')))),
        'host_started_at_epoch_seconds':HOST_STARTED_AT_EPOCH_SECONDS,
        'discovery':discovery_registration_health(),
        **auto_pairing_health(),
        **host_lifecycle_state(),
    }

@app.get('/v1/pairing/auto')
def auto_pairing_endpoint():
    """Hand the owner app the host pairing token; no copy-paste step.

    Disabled on a public deployment: there the token must be supplied by the
    owner through the normal account flow, never by an open GET.
    """
    if BRIDGE_ROLE!='MAIN':
        raise HTTPException(409,detail={'code':'AUTO_PAIRING_MAIN_ONLY',
            'message':'Automatic pairing exists on the Main Bridge only'})
    if PUBLIC_EXPOSURE:
        raise HTTPException(403,detail={'code':'AUTO_PAIRING_PUBLIC_MODE_BLOCKED',
            'message':'Automatic pairing is disabled on a public deployment'})
    if not AUTO_PAIRING_ENABLED:
        raise HTTPException(503,detail={'code':'AUTO_PAIRING_DISABLED',
            'message':'Automatic pairing is turned off on this host'})
    if PAIRING_VAULT_STATUS!='READY':
        raise HTTPException(503,detail={'code':'PAIRING_VAULT_'+PAIRING_VAULT_STATUS,
            'message':'The pairing vault is not ready; manual pairing still works'})
    try:
        info=ensure_auto_pairing(force=False)
    except Exception as exc:
        raise HTTPException(503,detail={'code':'AUTO_PAIRING_UNAVAILABLE',
            'message':'Automatic pairing failed: '+str(exc)[:120]}) from exc
    return JSONResponse({
        'paired':True,'auto_pairing':'ENABLED','bridge_role':BRIDGE_ROLE,
        'bridge_url':bridge_public_url(),'pairing_id':info['pairing_id'],
        'pairing_token':info['pairing_token'],
        'expires_at':iso(datetime.fromtimestamp(info['expires_at'],timezone.utc)),
        'expires_epoch':info['expires_at'],
    },headers={'Cache-Control':'no-store','Pragma':'no-cache'})

@app.post('/v1/pairing/rotate')
def rotate_auto_pairing(authorization:str|None=Header(default=None)):
    """Rotate the host token. The previous token keeps a short grace window."""
    if BRIDGE_ROLE!='MAIN':
        raise HTTPException(409,detail={'code':'AUTO_PAIRING_MAIN_ONLY',
            'message':'Automatic pairing exists on the Main Bridge only'})
    auth(authorization,'app')
    if PAIRING_VAULT_STATUS!='READY':
        raise HTTPException(503,detail={'code':'PAIRING_VAULT_'+PAIRING_VAULT_STATUS,
            'message':'The pairing vault is not ready; rotation is blocked'})
    try:
        info=ensure_auto_pairing(force=True)
    except Exception as exc:
        raise HTTPException(503,detail={'code':'AUTO_PAIRING_UNAVAILABLE',
            'message':'Automatic pairing failed: '+str(exc)[:120]}) from exc
    return JSONResponse({
        'rotated':True,'auto_pairing':'ENABLED','bridge_url':bridge_public_url(),
        'pairing_id':info['pairing_id'],'pairing_token':info['pairing_token'],
        'expires_at':iso(datetime.fromtimestamp(info['expires_at'],timezone.utc)),
        'expires_epoch':info['expires_at'],
        'previous_token_grace_seconds':AUTO_PAIR_GRACE_SECONDS,
    },headers={'Cache-Control':'no-store','Pragma':'no-cache'})

@app.get('/health/config')
def configuration_health():
    # Render Support remains queryable on Free ephemeral storage; readiness and
    # every execution write remain fail-closed until a durable Main is selected.
    managed_config()
    try:
        with tx(True) as c:
            c.execute('SELECT 1').fetchone()
    except Exception as error:
        raise HTTPException(503, detail={'code':'DATABASE_UNAVAILABLE','message':'Bridge storage is unavailable'}) from error
    # A Linux deployment may be used only after the root agent has independently
    # attested per-pairing OS identity, Wine-prefix and terminal-process isolation.
    # Do not report a blanket BLOCKED value when that evidence is healthy, and do
    # not report VERIFIED merely because Linux-host mode is enabled.
    host = None
    if LINUX_HOST_MODE:
        # Configuration health remains distinct from execution readiness. Report
        # BLOCKED when the root agent/isolated slots are missing; /health/ready and
        # account registration independently refuse to proceed until attested.
        try:
            host = linux_host_report()
        except HTTPException:
            host = None
    isolation = linux_slot_isolation(host)
    backup = (host or {}).get('backup') if isinstance(host, dict) else None
    if not isinstance(backup, dict):
        backup = {'status': 'NOT_VERIFIED'}
    isolation_verified = bool(
        LINUX_HOST_MODE and isolation.get('enabled') and isolation.get('ready')
    )
    isolation_status = (
        'VERIFIED' if isolation_verified
        else 'BLOCKED' if LINUX_HOST_MODE
        else 'WORKER_ATTESTATION_REQUIRED'
    )
    pairing_blockers=automatic_pairing_configuration_blockers()
    key_fingerprint=management_step_up_key_fingerprint()
    return {
        'status': 'configured' if not pairing_blockers else 'incomplete',
        'database': 'ok',
        'managed_execution': 'configured',
        'bridge_role':BRIDGE_ROLE,
        'live_execution_configured':LIVE_EXECUTION_CONFIGURED,
        'live_execution_enabled':live_execution_enabled(),
        'automatic_pairing_ready': not pairing_blockers,
        'automatic_pairing_blockers': pairing_blockers,
        'worker_bootstrap_configured': len(secret_value('WORKER_BOOTSTRAP_TOKEN')) >= 32,
        'management_identity_configured': bool(key_fingerprint),
        'host_profile': HOST_PROFILE,
        # Render supplies these non-secret deployment identifiers automatically.
        'render_service_name': os.getenv('RENDER_SERVICE_NAME',''),
        'render_git_repo_slug': os.getenv('RENDER_GIT_REPO_SLUG',''),
        'render_git_branch': os.getenv('RENDER_GIT_BRANCH',''),
        'render_git_commit': os.getenv('RENDER_GIT_COMMIT',''),
        'management_step_up_key_fingerprint_sha256': key_fingerprint,
        'management_step_up_issuer': MANAGEMENT_STEP_UP_ISSUER if key_fingerprint else '',
        'management_step_up_audience': MANAGEMENT_STEP_UP_AUDIENCE if key_fingerprint else '',
        'news_provider_configured': news_provider_configuration()['configured'],
        'news_provider_kind': news_provider_configuration()['kind'],
        'per_user_terminal_isolation': isolation_status,
        'multi_user_terminal_isolation': 'VERIFIED' if isolation_verified else 'NOT_VERIFIED',
        'linux_host_mode': LINUX_HOST_MODE,
        'isolated_slots': int(isolation.get('active_slots', 0)) if isolation_verified else 0,
        'max_isolated_slots': int(isolation.get('max_slots', 0)) if isolation_verified else 0,
        'backup': backup,
        **host_lifecycle_state(),
    }
@app.get('/health/ready')
def readiness():
    """Report infrastructure and isolated-slot capacity without claiming an account is logged in."""
    if BRIDGE_ROLE=='SUPPORT':
        discovery=main_registration_snapshot()
        return {'status':'support-only','bridge_role':'SUPPORT','live_execution_enabled':False,
                'main_bridge_status':discovery['status'],'last_heartbeat':discovery['last_heartbeat'],
                'message':'Render Support has no execution authority'}
    if not durable_execution_enabled():
        raise HTTPException(503, detail={'code':'NON_DURABLE_STORAGE','message':'Execution readiness is disabled because this deployment uses ephemeral storage'})
    try:
        managed_config()
        pairing_blockers=automatic_pairing_configuration_blockers()
        if pairing_blockers:
            raise HTTPException(503,detail={
                'code':'AUTO_PAIRING_CONFIGURATION_INCOMPLETE',
                'message':'Automatic pairing and worker provisioning are not fully configured',
                'blockers':pairing_blockers,
            })
        with tx() as c: c.execute('SELECT 1').fetchone()
        host=linux_host_report()
    except HTTPException:
        raise
    except Exception:
        raise HTTPException(503, detail={'code':'DATABASE_UNAVAILABLE','message':'Bridge storage is unavailable'})
    if LINUX_HOST_MODE:
        isolation=linux_slot_isolation(host)
        if not isolation.get('enabled') or not isolation.get('ready'):
            raise HTTPException(503,detail={'code':'PER_USER_TERMINAL_ISOLATION_REQUIRED','message':'Root host agent has not verified isolated per-user MT5 slot capacity'})
        return {'status':'ready','database':'ok','managed_execution':'configured',
                'per_user_terminal_isolation':'VERIFIED','isolated_slots':int(isolation.get('active_slots',0)),
                'max_isolated_slots':int(isolation.get('max_slots',1)),
                'host_profile':HOST_PROFILE,'idle_timeout_seconds':HOST_IDLE_TIMEOUT_SECONDS,
                'host_started_at_epoch_seconds':HOST_STARTED_AT_EPOCH_SECONDS,**host_lifecycle_state()}
    if not verified_terminal_pairing_exists():
        raise HTTPException(503, detail={'code':'NO_VERIFIED_TERMINAL_PAIRING','message':'Durable storage and configuration are present, but no real terminal pairing has a fresh authenticated EA heartbeat and READY worker state'})
    return {'status':'ready','database':'ok','managed_execution':'configured',
            'per_user_terminal_isolation':'WORKER_ATTESTATION_REQUIRED','verified_terminal_pairing':'healthy',
            'host_profile':HOST_PROFILE,'idle_timeout_seconds':HOST_IDLE_TIMEOUT_SECONDS,
            'host_started_at_epoch_seconds':HOST_STARTED_AT_EPOCH_SECONDS,**host_lifecycle_state()}


@app.post('/v1/owner/bootstrap-code')
def create_owner_bootstrap_code(request:Request, x_management_identity:str|None=Header(default=None)):
    """Issue a one-use ten-minute bootstrap code to a signed DestinedFX management session."""
    require_durable_execution()
    if not x_management_identity:
        raise HTTPException(401,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED','message':'A signed management identity is required to issue a pairing bootstrap code'})
    _management_identity_claims(x_management_identity)
    ip=client_ip(request); window=int(time.time()//60)
    rate_key=digest('owner-bootstrap:'+ip)
    with tx(True) as c:
        row=c.execute('SELECT window,count FROM request_rate WHERE token_hash=?',(rate_key,)).fetchone()
        if row and row['window']==window and row['count']>=OWNER_BOOTSTRAP_RATE:
            raise HTTPException(429,detail={'code':'RATE_LIMITED','message':'Bootstrap code issuance rate limit exceeded'})
        count=(row['count']+1) if row and row['window']==window else 1
        c.execute('INSERT OR REPLACE INTO request_rate(token_hash,window,count) VALUES(?,?,?)',(rate_key,window,count))
    code,ttl=issue_owner_bootstrap_code()
    return {'owner_bootstrap_code':code,'expires_in_seconds':ttl}

@app.post('/v1/pairings',status_code=201)
def create_pair(request:Request, x_owner_bootstrap:str|None=Header(default=None), x_management_identity:str|None=Header(default=None)):
    require_demo_registration_storage()
    # Validate the short-lived signed tenant identity before consuming the owner's one-time code.
    if not x_management_identity:
        raise HTTPException(401,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED','message':'A signed management identity is required for MT5 pairing'})
    identity=_management_identity_claims(x_management_identity)
    # Public pairing additionally requires the owner's one-time 10-minute bootstrap code.
    if PUBLIC_EXPOSURE and not consume_owner_bootstrap_code(x_owner_bootstrap or ''):
        raise HTTPException(401,'Owner bootstrap code required')
    ip=client_ip(request); t=time.time()
    with tx(True) as c:
        row=c.execute('SELECT * FROM rate WHERE ip=?',(ip,)).fetchone()
        if row and t-row['window']<60 and row['count']>=PAIR_RATE: raise HTTPException(429,'Pairing rate limit exceeded')
        if row and t-row['window']<60: c.execute('UPDATE rate SET count=count+1 WHERE ip=?',(ip,))
        else: c.execute('INSERT OR REPLACE INTO rate VALUES(?,?,1)',(ip,t))
        pairing_id=str(uuid.uuid4()); code=secrets.token_urlsafe(12); app_token=token(); exp=t+600
        c.execute('INSERT INTO pairings(id,code_hash,app_hash,expires,created,owner_subject,owner_tenant) VALUES(?,?,?,?,?,?,?)',(pairing_id,digest(code),digest(app_token),exp,t,identity['sub'] if identity else None,identity.get('tenant_id') if identity else None))
    return {'pairing_id':pairing_id,'pairing_code':code,'app_token':app_token,'expires_at':iso(datetime.fromtimestamp(exp,timezone.utc))}
@app.post('/v1/app/auto-pair')
def auto_pair_app(request:Request, body:dict,
                  x_management_identity:str|None=Header(default=None)):
    """Create/reuse a permanent app pairing for a signed owner device and account profile."""
    require_durable_execution()
    if not x_management_identity:
        raise HTTPException(401,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED',
            'message':'A signed Management identity is required for automatic pairing'})
    identity=_management_identity_claims(x_management_identity)
    raw_key=secret_value('CREDENTIALS_FERNET_KEY')
    if not raw_key:
        raise HTTPException(503,detail={'code':'AUTO_PAIR_ENCRYPTION_KEY_REQUIRED',
            'message':'Automatic pairing encryption is not configured'})
    try:
        fernet=Fernet(raw_key.encode('ascii'))
    except Exception as exc:
        raise HTTPException(503,detail={'code':'AUTO_PAIR_ENCRYPTION_KEY_INVALID',
            'message':'Automatic pairing encryption is not configured'}) from exc
    brand=str(body.get('broker_brand','')).strip().upper()
    mode=str(body.get('account_mode','')).strip().upper()
    device_id=str(body.get('device_id','')).strip().lower()
    if brand not in ('FBS','EXNESS','ICMARKETS','HFM','DERIV','XS') or mode not in ('DEMO','LIVE'):
        raise HTTPException(422,detail={'code':'PROFILE_INVALID','message':'A supported broker and account mode are required'})
    ip=client_ip(request)
    timestamp=time.time()
    with tx(True) as c:
        rate=c.execute('SELECT window,count FROM rate WHERE ip=?',(ip,)).fetchone()
        if rate and timestamp-float(rate['window'])<60 and int(rate['count'])>=PAIR_RATE:
            raise HTTPException(429,detail={'code':'RATE_LIMITED','message':'Automatic pairing rate limit exceeded'})
        if rate and timestamp-float(rate['window'])<60:
            c.execute('UPDATE rate SET count=count+1 WHERE ip=?',(ip,))
        else:
            c.execute('INSERT OR REPLACE INTO rate(ip,window,count) VALUES(?,?,1)',(ip,timestamp))
        try:
            result=ensure_permanent_pairing(
                c,fernet,
                owner_subject=identity['sub'],
                owner_tenant=identity['tenant_id'],
                device_id=device_id,
                profile_key=brand+'_'+mode,
                now=timestamp,
            )
        except PermanentPairingError as exc:
            status=409 if exc.code=='PAIRING_REVOKED' else 503 if 'UNREADABLE' in exc.code or 'VAULT' in exc.code else 422
            raise HTTPException(status,detail={'code':exc.code,'message':'Automatic pairing could not be completed safely'}) from exc
    return {
        'pairing_id':result['pairing_id'],
        'pairing_code':result['pairing_code'],
        'app_token':result['app_token'],
        'expires_at':iso(datetime.fromtimestamp(result['expires_epoch'],timezone.utc)),
        'reused':result['reused'],
        'permanent':True,
    }


@app.post('/v1/terminal/claim')
def claim(x:Claim):
    require_durable_execution()
    for k in ('login','server','company','currency','account_mode'):
        if k not in x.account or not x.account[k] or len(x.account[k])>128: raise HTTPException(422,'Invalid account identity')
    if x.account['account_mode'] not in ('DEMO','LIVE'): raise HTTPException(422,'Unverified account mode')
    terminal_token=token(); terminal_id=str(uuid.uuid4()); t=time.time()
    with tx(True) as c:
        rows=c.execute('SELECT * FROM pairings WHERE consumed=0 AND expires>?',(t,)).fetchall()
        found=next((r for r in rows if hmac.compare_digest(r['code_hash'],digest(x.pairing_code))),None)
        if found is None: raise HTTPException(401,'Invalid or expired pairing code')
        managed=c.execute('SELECT login_enc,server_enc,account_mode,broker_brand FROM managed_accounts WHERE pairing_id=? AND revoked=0',(found['id'],)).fetchone()
        if managed:
            fernet,_=managed_config()
            expected_login=fernet.decrypt(managed['login_enc'].encode()).decode()
            expected_server=fernet.decrypt(managed['server_enc'].encode()).decode()
            reported_mode=x.account.get('account_mode')
            if (reported_mode not in ('DEMO','LIVE') or x.account['login']!=expected_login or
                not broker_server_matches(managed['broker_brand'],expected_server,x.account['server']) or
                not broker_company_matches(managed['broker_brand'],x.account.get('company'))):
                raise HTTPException(401,'Terminal-reported broker, login, server or mode does not match the managed account')
            if managed['account_mode']=='UNVERIFIED':
                if reported_mode != 'DEMO':
                    raise HTTPException(401,'An unverified profile may only be enrolled as DEMO')
                c.execute("UPDATE managed_accounts SET account_mode='DEMO' WHERE pairing_id=? AND account_mode='UNVERIFIED'",(found['id'],))
            elif reported_mode != managed['account_mode']:
                raise HTTPException(401,'Terminal-reported broker, login, server or mode does not match the managed account')
        c.execute('UPDATE pairings SET consumed=1,terminal_hash=?,terminal_id=?,instance_id=?,account=? WHERE id=? AND consumed=0',(digest(terminal_token),terminal_id,x.terminal_instance_id,json.dumps(x.account,separators=(',',':')),found['id']))
        if c.total_changes<1: raise HTTPException(409,'Pairing code already consumed')
    log_ea_connected('claim', x.account['login'], x.account['server'], x.account['account_mode'], 'CLAIMED', '', force=True)
    return {'terminal_id':terminal_id,'terminal_token':terminal_token,'poll_seconds':2}
def _stable_signal(signal):
    if not isinstance(signal,dict): return None
    fields=('state','strategy','execution_state','symbol','timeframe','direction','entry','actual_entry','submitted_at','opened_at','stop_loss','take_profit','risk_percent','requested_volume','executed_volume','order_retcode','order','deal','position','cost_model','news_status','news_detail','news_source','news_event','news_currency')
    return {key:signal[key] for key in fields if key in signal}

def _trade_event_signature(identity,status,payload):
    kind=payload.get('kind') if isinstance(payload,dict) else None
    signal=payload.get('signal') if isinstance(payload,dict) else None
    if not signal and kind=='last_signal': signal=payload
    stable={'kind':kind,'signal':_stable_signal(signal),'status':status}
    if kind=='closed_position':
        fields=('ticket','position_id','symbol','direction','entry_price','opened_at','closed_at','volume','price','profit','commission','swap','fees')
        stable['lifecycle']=payload.get('lifecycle')
        stable['closed_volume']=payload.get('closed_volume')
        stable['remaining_volume']=payload.get('remaining_volume')
        stable['deals']=[{key:d[key] for key in fields if key in d} for d in payload.get('deals',[]) if isinstance(d,dict)]
        wanted=identity.split(':',1)[1] if identity.startswith('position:') else ''
        pos_fields=('ticket','position_id','symbol','direction','volume','open_price','stop_loss','take_profit','swap','floating_profit')
        stable['position']=[{key:x[key] for key in pos_fields if key in x} for x in payload.get('positions',[]) if isinstance(x,dict) and str(x.get('position_id',''))==wanted]
    return digest(json.dumps({'identity':identity,'snapshot':stable},sort_keys=True,separators=(',',':'),default=str))

def _append_trade_ledger_event(c,pairing_id,identity):
    row=c.execute('SELECT * FROM trade_ledger WHERE pairing_id=? AND identity=?',(pairing_id,identity)).fetchone()
    if not row: return
    payload=json.loads(row['payload'])
    signature=_trade_event_signature(identity,row['status'],payload)
    previous=c.execute('SELECT signature FROM trade_ledger_events WHERE pairing_id=? AND identity=? ORDER BY id DESC LIMIT 1',(pairing_id,identity)).fetchone()
    if previous and previous['signature']==signature: return
    c.execute('''INSERT INTO trade_ledger_events(pairing_id,identity,account_mode,position_id,order_ticket,deal_ticket,symbol,direction,status,payload,signature,created)
                 VALUES(?,?,?,?,?,?,?,?,?,?,?,?)''',
              (pairing_id,identity,row['account_mode'],row['position_id'],row['order_ticket'],row['deal_ticket'],row['symbol'],row['direction'],row['status'],row['payload'],signature,row['updated']))
    if notifications is None:
        return
    account=payload.get('account') or {}
    signal=payload.get('signal') or {}
    deals=payload.get('deals') or []
    def finite(value):
        try:
            number=float(value)
            return number if math.isfinite(number) else None
        except (TypeError,ValueError):
            return None
    profit=None
    if deals:
        profit=sum(finite(deal.get('profit')) or 0.0 for deal in deals if isinstance(deal,dict))
    volume=finite(payload.get('closed_volume')) or finite(signal.get('volume')) or finite(payload.get('volume'))
    stop=finite(signal.get('stop_loss')) or finite(payload.get('stop_loss'))
    target=finite(signal.get('take_profit')) or finite(payload.get('take_profit'))
    close_price=finite(deals[-1].get('price')) if deals else None
    close_reason='OPEN'
    event='trade.opened' if row['status']=='OPEN' else 'trade.closed'
    if row['status']!='OPEN' and close_price is not None:
        tolerance=max(1e-9,abs((target or 0.0)-(stop or 0.0))*0.05)
        if target and abs(close_price-target)<=tolerance:
            close_reason='TAKE_PROFIT'; event='trade.tp_hit'
        elif stop and abs(close_price-stop)<=tolerance:
            close_reason='STOP_LOSS'; event='trade.sl_hit'
        else:
            close_reason='CLOSED'
    notifications.enqueue(c,pairing_id,event,{
        'login':str(account.get('login') or ''),
        'server':str(account.get('server') or ''),
        'symbol':str(row['symbol'] or ''),
        'direction':str(row['direction'] or ''),
        'volume':volume if volume is not None else '',
        'profit':round(profit,2) if profit is not None else '',
        'status':row['status'],
        'position_id':str(row['position_id'] or ''),
        'ticket':str(row['deal_ticket'] or ''),
        'entry':finite(signal.get('entry')) or '',
        'stop_loss':stop if stop is not None else '',
        'take_profit':target if target is not None else '',
        'close_reason':close_reason,
    },f"trade:{identity}:{row['status']}:{signature[:16]}")

def ingest_trade_ledger(c, pairing_id, account_mode, payload, received):
    account=payload.get('account') or {}
    open_positions={str(x.get('position_id')):x for x in payload.get('open_positions',[]) if isinstance(x,dict) and x.get('position_id') is not None}
    signal=payload.get('last_signal') or {}
    signal_position=str(signal.get('position',''))
    try: executed=float(signal.get('executed_volume',0) or 0)
    except (TypeError,ValueError): executed=0.0
    for deal in payload.get('closed_deals',[]):
        position=str(deal.get('position_id',''))
        identity='position:'+position if position else 'deal:'+str(deal.get('ticket',''))
        if identity.endswith(':'): continue
        existing=c.execute('SELECT payload FROM trade_ledger WHERE pairing_id=? AND identity=?',(pairing_id,identity)).fetchone()
        preserved_signal=None
        if existing:
            old=json.loads(existing['payload'])
            deals=old.get('deals',[])
            preserved_signal=old.get('signal')
            if not preserved_signal and old.get('kind')=='last_signal': preserved_signal=old
            if not any(str(x.get('ticket'))==str(deal.get('ticket')) for x in deals): deals.append(deal)
        else:
            deals=[deal]
            if position and signal_position==position and executed>0:
                fill_doc={'kind':'confirmed_fill','account':account,'signal':signal,'positions':payload.get('open_positions',[])}
                c.execute('''INSERT OR IGNORE INTO trade_ledger(pairing_id,identity,account_mode,position_id,order_ticket,deal_ticket,symbol,direction,status,payload,first_seen,updated)
                             VALUES(?,?,?,?,?,?,?,?,?,?,?,?)''',
                          (pairing_id,identity,account_mode,position,str(signal.get('order','')) or None,str(signal.get('deal','')) or None,str(signal.get('symbol',deal.get('symbol',''))),str(signal.get('direction','')) or None,'OPEN',json.dumps(fill_doc,separators=(',',':')),received,received))
                _append_trade_ledger_event(c,pairing_id,identity)
                preserved_signal=signal
        doc={'kind':'closed_position','account':account,'deals':deals,'positions':payload.get('open_positions',[]),'signal':preserved_signal or (signal if position and signal_position==position and executed>0 else None)}
        try: closed_volume=sum(float(x.get('volume',0)) for x in deals)
        except (TypeError,ValueError): closed_volume=0.0
        remaining=open_positions.get(position,{}).get('volume',0.0) if position else 0.0
        try: remaining=float(remaining or 0.0)
        except (TypeError,ValueError): remaining=0.0
        doc['closed_volume']=closed_volume; doc['remaining_volume']=remaining
        lifecycle='OPEN' if remaining>1e-9 else 'CLOSED'; doc['lifecycle']=lifecycle
        c.execute('''INSERT INTO trade_ledger(pairing_id,identity,account_mode,position_id,order_ticket,deal_ticket,symbol,direction,status,payload,first_seen,updated)
                     VALUES(?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(pairing_id,identity) DO UPDATE SET payload=excluded.payload,updated=excluded.updated,status=excluded.status,deal_ticket=excluded.deal_ticket''',
                  (pairing_id,identity,account_mode,position,str(preserved_signal.get('order','')) if isinstance(preserved_signal,dict) and preserved_signal.get('order') else None,str(deal.get('ticket','')),str(deal.get('symbol','')),str((preserved_signal or {}).get('direction') or deal.get('direction') or '') or None,lifecycle,json.dumps(doc,separators=(',',':')),received,received))
        _append_trade_ledger_event(c,pairing_id,identity)
    if signal and signal.get('position') and executed>0:
        position=str(signal.get('position')); identity='position:'+position
        exists=c.execute('SELECT status FROM trade_ledger WHERE pairing_id=? AND identity=?',(pairing_id,identity)).fetchone()
        if not exists or exists['status']!='CLOSED':
            document={'kind':'last_signal','account':account,'signal':signal,'positions':payload.get('open_positions',[])}
            c.execute('''INSERT INTO trade_ledger(pairing_id,identity,account_mode,position_id,order_ticket,deal_ticket,symbol,direction,status,payload,first_seen,updated)
                         VALUES(?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(pairing_id,identity) DO UPDATE SET payload=excluded.payload,updated=excluded.updated,status=excluded.status,order_ticket=excluded.order_ticket,deal_ticket=excluded.deal_ticket''',
                      (pairing_id,identity,account_mode,position,str(signal.get('order','')) or None,str(signal.get('deal','')) or None,str(signal.get('symbol','')),str(signal.get('direction','')) or None,'OPEN',json.dumps(document,separators=(',',':')),received,received))
            _append_trade_ledger_event(c,pairing_id,identity)

BROKER_QUOTE_MAX_AGE_MS = 15_000
BROKER_QUOTE_FUTURE_SKEW_MS = 3_000

def fresh_terminal_broker_quotes(beat, now_ms=None):
    """Return only fresh two-sided quotes directly observed by the paired MT5 terminal."""
    if not isinstance(beat,dict):
        return []
    now_ms = int(time.time()*1000) if now_ms is None else int(now_ms)
    rows = beat.get('broker_quotes')
    if not isinstance(rows,list):
        return []
    accepted = []
    seen = set()
    for row in rows:
        if not isinstance(row,dict):
            continue
        symbol = row.get('symbol')
        try:
            bid = float(row.get('bid'))
            ask = float(row.get('ask'))
            digits = int(row.get('digits',5))
            timestamp_ms = int(row.get('timestamp_ms'))
        except (TypeError,ValueError,OverflowError):
            continue
        age_ms = now_ms - timestamp_ms
        if (not isinstance(symbol,str) or not symbol.strip() or any(ord(ch)<32 or ord(ch)==127 for ch in symbol) or
            not math.isfinite(bid) or not math.isfinite(ask) or bid<=0 or ask<bid or
            digits<0 or digits>12 or timestamp_ms<=0 or
            age_ms < -BROKER_QUOTE_FUTURE_SKEW_MS or age_ms > BROKER_QUOTE_MAX_AGE_MS):
            continue
        key=symbol.strip().upper()
        if key in seen:
            continue
        seen.add(key)
        row_out={'symbol':symbol.strip(),'bid':bid,'ask':ask,'digits':digits,'timestamp_ms':timestamp_ms,
                         'age_ms':max(0,age_ms),'source':'MT5_TERMINAL'}
        for _spec_field in ('tick_value','tick_size','contract_size','min_lot','max_lot',
                            'lot_step','stop_level_pts','freeze_level_pts','margin_per_lot'):
            _spec_value=row.get(_spec_field)
            if isinstance(_spec_value,(int,float)) and not isinstance(_spec_value,bool) and math.isfinite(float(_spec_value)):
                row_out[_spec_field]=float(_spec_value)
        accepted.append(row_out)
    return accepted

def fresh_terminal_broker_candles(beat, now_ms=None):
    """Return bounded, structurally valid OHLC bars reported by the paired MT5 terminal."""
    if not isinstance(beat,dict):
        return []
    now_ms = int(time.time()*1000) if now_ms is None else int(now_ms)
    rows = beat.get('broker_candles')
    if not isinstance(rows,list):
        return []
    accepted = []
    seen = set()
    supported = {'M1','M5','M15','M30','H1','H4','D1','W1'}
    for row in rows[:8000]:
        if not isinstance(row,dict):
            continue
        symbol = row.get('symbol')
        timeframe = row.get('timeframe')
        try:
            stamp = int(row.get('timestamp_ms'))
            o,h,l,c = (float(row.get(k)) for k in ('open','high','low','close'))
            volume = float(row.get('volume',0.0))
        except (TypeError,ValueError,OverflowError):
            continue
        if (not isinstance(symbol,str) or not symbol.strip() or
            any(ord(ch)<32 or ord(ch)==127 for ch in symbol) or
            timeframe not in supported or stamp<=0 or stamp>now_ms+BROKER_QUOTE_FUTURE_SKEW_MS or
            not all(math.isfinite(v) and v>0 for v in (o,h,l,c)) or
            not math.isfinite(volume) or volume<0 or
            h<max(o,c,l) or l>min(o,c,h) or row.get('complete') is not True):
            continue
        key=(symbol.strip().upper(),timeframe,stamp)
        if key in seen:
            continue
        seen.add(key)
        accepted.append({'symbol':symbol.strip(),'timeframe':timeframe,'timestamp_ms':stamp,
                         'open':o,'high':h,'low':l,'close':c,'volume':volume,
                         'complete':True,'source':'MT5_TERMINAL'})
    accepted.sort(key=lambda item:(item['symbol'].upper(),item['timeframe'],item['timestamp_ms']))
    return accepted

def safe_terminal_chart_symbol(value):
    if not isinstance(value,str):
        return ''
    symbol=value.strip()
    if not symbol or len(symbol)>32 or not re.fullmatch(r'[A-Za-z0-9._#-]{1,32}',symbol):
        return ''
    return symbol



@app.get('/v1/mt5/server-catalog')
def mt5_server_catalog(broker: str = Query(..., min_length=2, max_length=64),
                       mode: str = Query(..., min_length=4, max_length=4),
                       q: str = Query(default='', max_length=96)):
    """Honest catalogue status + any readable labels for a typed broker name.

    Genuine MT5 servers.dat files are obfuscated, so ``servers`` is
    normally empty even when a catalogue is installed; ``catalog_status``
    / ``catalog_available`` / ``message`` say which case it is instead of
    inventing server names or claiming no catalogue exists."""
    broker_query = broker.strip()
    account_mode = mode.strip().upper()
    normalized_broker = re.sub(r'[^A-Za-z0-9]', '', broker_query)
    if (len(normalized_broker) < 2 or len(normalized_broker) > 64 or
        not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9 .&_-]{1,63}', broker_query) or
        account_mode not in {'DEMO', 'LIVE'}):
        raise HTTPException(400, detail={'code': 'INVALID_BROKER_SEARCH_OR_MODE'})
    search_query = q.strip() or broker_query
    status = catalogue_status()
    if len(search_query) < 2:
        return {'broker': broker_query, 'mode': account_mode, 'servers': [], 'count': 0,
                'catalog_available': status['catalog_available'],
                'catalogue_available': status['catalog_available'],
                'catalog_status': status['catalog_status'],
                'labels_readable': status['labels_readable'],
                'message': status['message'],
                'source': 'MT5 Config/servers.dat'}
    rows = search_mt5_servers(broker_query, account_mode, search_query)
    return {
        'broker': broker_query,
        'mode': account_mode,
        'servers': rows,
        'count': len(rows),
        'catalog_available': status['catalog_available'] or bool(rows),
        'catalogue_available': status['catalog_available'] or bool(rows),
        'catalog_status': status['catalog_status'],
        'labels_readable': status['labels_readable'] or bool(rows),
        'message': status['message'],
        'source': 'MT5 Config/servers.dat',
    }


BROKER_SERVER_BRANDS = {
    'DERIV': ('Deriv', ('Deriv',), 'Deriv.com'),
    'FBS': ('FBS', ('FBS',), 'FBS Markets'),
    'EXNESS': ('Exness', ('Exness',), 'Exness'),
    'HFM': ('HFM', ('HFM', 'HFMarkets', 'HF Markets'), 'HFM'),
}


def _broker_server_brand(value):
    brand = str(value or '').strip().upper()
    if brand not in BROKER_SERVER_BRANDS:
        raise HTTPException(422, detail={'code': 'SERVER_BRAND_UNSUPPORTED',
                                         'message': 'Broker must be one of DERIV, FBS, EXNESS or HFM'})
    return brand


def _broker_server_mode(value):
    mode = str(value or '').strip().upper()
    if mode not in {'DEMO', 'LIVE'}:
        raise HTTPException(422, detail={'code': 'SERVER_MODE_INVALID',
                                         'message': 'Account mode must be DEMO or LIVE'})
    return mode


def _broker_server_company(brand, value):
    default = BROKER_SERVER_BRANDS[brand][2]
    company = str(value or '').strip()
    if not company:
        return default
    if not any(prefix.casefold() in company.casefold() for prefix in BROKER_SERVER_BRANDS[brand][1]):
        raise HTTPException(422, detail={'code': 'SERVER_COMPANY_MISMATCH',
                                         'message': f'Company does not match {brand}'})
    return company


def _broker_server_label(brand, value):
    server = str(value or '').strip()
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{2,95}', server):
        raise HTTPException(422, detail={'code': 'SERVER_INVALID',
                                         'message': 'Server must use letters, digits, dot, dash or underscore only'})
    if not any(server.casefold().startswith(prefix.casefold()) for prefix in BROKER_SERVER_BRANDS[brand][1]):
        raise HTTPException(422, detail={'code': 'SERVER_INVALID',
                                         'message': f'Server must start with the {brand} name'})
    return server


def _broker_server_json(row):
    return {
        'id': row['id'],
        'broker_brand': row['broker_brand'],
        'server': row['server'],
        'company': row['company'],
        'account_mode': row['account_mode'],
        'enabled': bool(row['enabled']),
        'source': row['source'],
        'created': row['created'],
        'updated': row['updated'],
    }


def _record_broker_server_event(connection, pairing_id, server_id, action, payload):
    connection.execute(
        'INSERT INTO broker_server_events(pairing_id,server_id,action,payload,created) VALUES(?,?,?,?,?)',
        (pairing_id, server_id, action, json.dumps(payload, separators=(',', ':')), time.time()),
    )


def require_app_token(authorization: str | None = Header(default=None)):
    return auth(authorization, 'app')


@app.post('/v1/app/mt5/servers-dat')
async def upload_servers_dat(request: Request, p: dict = Depends(require_app_token)):
    """Ops-recovery catalogue import. The app never calls this.

    Sign-in parity is in-app: the bridge seeds the bundled merged
    catalogue itself at startup and before every login attempt
    (catalogue_seed), so no user upload exists. This authenticated
    endpoint remains only as an operator recovery route.

    Pairing Bearer auth is mandatory: an unauthenticated catalogue
    replacement could redirect a live password to a rogue server. The
    request carries no password and none is logged. Importing a
    catalogue only makes sign-in possible; entries stay fail-closed
    behind the broker proof gate (_require_broker_proven) until the
    exact broker/mode is proven.
    """
    template = os.getenv('DESTINEDFX_MT5_TERMINAL_TEMPLATE', '').strip()
    if not template:
        raise HTTPException(503, detail={
            'code': 'SERVERS_DAT_IMPORT_NOT_CONFIGURED',
            'message': 'Terminal server-list import is not configured on the host yet. You are not signed in.'})
    declared = request.headers.get('content-length', '')
    if not declared.isdigit() or not MIN_SERVERS_DAT_BYTES <= int(declared) <= MAX_SERVERS_DAT_BYTES:
        raise HTTPException(413, detail={
            'code': 'SERVERS_DAT_SIZE_INVALID',
            'message': 'servers.dat must be between 8 KB and 4 MB.'})
    raw = await request.body()
    if len(raw) != int(declared):
        raise HTTPException(400, detail={
            'code': 'SERVERS_DAT_SIZE_INVALID',
            'message': 'The uploaded file did not arrive intact. Choose servers.dat again.'})
    # Genuine catalogues are obfuscated (no readable labels), so the
    # superset guard is size + backup preservation against every
    # existing catalogue location, not a label comparison. A much
    # smaller upload is rejected unless the authenticated owner
    # explicitly sends X-Servers-Dat-Allow-Smaller: true.
    current_raws = [
        target.read_bytes() for target in catalogue_paths(template) if target.is_file()
    ]
    allow_smaller = request.headers.get('x-servers-dat-allow-smaller', '').strip().lower() == 'true'
    try:
        checked = validate_servers_dat(
            raw,
            filename=request.headers.get('x-servers-dat-filename', ''),
            expected_sha256=request.headers.get('x-servers-dat-sha256', ''),
            broker_brand=request.headers.get('x-broker-brand', ''),
            account_mode=request.headers.get('x-account-mode', ''),
            exact_server=request.headers.get('x-exact-server', ''),
            current_raws=current_raws,
            allow_smaller=allow_smaller,
        )
        installed = install_servers_dat(template, raw, checked['sha256'])
    except ServersDatImportError as failure:
        raise HTTPException(failure.status, detail={
            'code': failure.code, 'message': failure.message})
    logging.info(
        'servers_dat_import pairing=%s broker=%s mode=%s server=%s size=%s sha256_prefix=%s backup=%s verification=%s',
        p['id'], request.headers.get('x-broker-brand', ''),
        request.headers.get('x-account-mode', ''), checked['server'],
        checked['size'], checked['sha256'][:8], installed['backup'],
        checked['verification'])
    return {
        'installed': True,
        'server': checked['server'],
        'size': checked['size'],
        'sha256_prefix': checked['sha256'][:8],
        'catalogue_version': checked['catalogue_version'],
        # Honest: an obfuscated catalogue cannot prove the exact
        # server is inside it. Only the sign-in retry proves that.
        'server_presence_verified': checked['server_presence_verified'],
        'verification': checked['verification'],
        'already_installed': checked['already_installed'],
        'backup_created': bool(installed['backup']),
        'previous_catalogue_preserved_in_backup': checked['previous_catalogue_preserved_in_backup'],
        'restart_required': True,
        'next': 'RETRY_SIGN_IN',
        'message': (
            'Server list file installed and checked by structure. '
            'Tap SIGN IN again to prove the exact server is in it.'
            if not checked['server_presence_verified'] else
            'Server list updated. Tap SIGN IN again.'
        ),
    }


@app.get('/v1/app/servers')
def list_broker_servers(broker_brand: str = Query(default='', max_length=20),
                        account_mode: str = Query(default='', max_length=4),
                        q: str = Query(default='', max_length=96),
                        include_disabled: bool = False,
                        p: dict = Depends(require_app_token)):
    brand = _broker_server_brand(broker_brand) if broker_brand.strip() else ''
    mode = _broker_server_mode(account_mode) if account_mode.strip() else ''
    sql = 'SELECT * FROM broker_servers WHERE pairing_id=?'
    params = [p['id']]
    if brand:
        sql += ' AND broker_brand=?'
        params.append(brand)
    if mode:
        sql += ' AND account_mode=?'
        params.append(mode)
    if not include_disabled:
        sql += ' AND enabled=1'
    if q.strip():
        sql += ' AND server LIKE ?'
        params.append(f'%{q.strip()}%')
    sql += ' ORDER BY server COLLATE NOCASE'
    with tx() as c:
        rows = c.execute(sql, params).fetchall()
    servers = [_broker_server_json(row) for row in rows]
    return {'servers': servers, 'count': len(servers), 'broker_brand': brand, 'account_mode': mode}


@app.post('/v1/app/servers', status_code=201)
def create_broker_server(x: BrokerServerCreate, p: dict = Depends(require_app_token)):
    brand = _broker_server_brand(x.broker_brand)
    server = _broker_server_label(brand, x.server)
    company = _broker_server_company(brand, x.company)
    mode = _broker_server_mode(x.account_mode)
    server_id = str(uuid.uuid4())
    now = time.time()
    with tx(True) as c:
        try:
            c.execute(
                'INSERT INTO broker_servers(id,pairing_id,broker_brand,server,company,account_mode,enabled,source,created,updated) '
                'VALUES(?,?,?,?,?,?,1,?,?,?)',
                (server_id, p['id'], brand, server, company, mode, 'MANUAL', now, now),
            )
        except sqlite3.IntegrityError:
            raise HTTPException(409, detail={'code': 'SERVER_EXISTS',
                                             'message': 'That server is already saved for this broker and mode'})
        _record_broker_server_event(c, p['id'], server_id, 'CREATE',
                                    {'server': server, 'company': company, 'account_mode': mode})
        row = c.execute('SELECT * FROM broker_servers WHERE id=?', (server_id,)).fetchone()
    return _broker_server_json(row)


@app.get('/v1/app/servers/events')
def broker_server_events(limit: int = Query(default=50, ge=1, le=200),
                         p: dict = Depends(require_app_token)):
    with tx() as c:
        rows = c.execute(
            'SELECT * FROM broker_server_events WHERE pairing_id=? ORDER BY id DESC LIMIT ?',
            (p['id'], limit),
        ).fetchall()
    events = [{
        'id': row['id'],
        'server_id': row['server_id'],
        'action': row['action'],
        'payload': json.loads(row['payload'] or '{}'),
        'created': row['created'],
    } for row in rows]
    return {'events': events, 'count': len(events)}


@app.post('/v1/app/servers/sync')
def sync_broker_servers(x: BrokerServerSync, p: dict = Depends(require_app_token)):
    brand = _broker_server_brand(x.broker_brand)
    mode = _broker_server_mode(x.account_mode)
    template = os.getenv('DESTINEDFX_MT5_TERMINAL_TEMPLATE', '').strip()
    labels = search_mt5_servers(brand, mode, terminal_root=template or None)
    company = _broker_server_company(brand, '')
    imported = []
    with tx(True) as c:
        for label in labels:
            row = c.execute(
                'SELECT * FROM broker_servers WHERE pairing_id=? AND broker_brand=? AND server=? AND account_mode=?',
                (p['id'], brand, label, mode),
            ).fetchone()
            now = time.time()
            if row is not None:
                c.execute('UPDATE broker_servers SET company=?,source=?,updated=? WHERE id=?',
                          (company, 'MT5_CATALOGUE', now, row['id']))
            else:
                server_id = str(uuid.uuid4())
                c.execute(
                    'INSERT INTO broker_servers(id,pairing_id,broker_brand,server,company,account_mode,enabled,source,created,updated) '
                    'VALUES(?,?,?,?,?,?,1,?,?,?)',
                    (server_id, p['id'], brand, label, company, mode, 'MT5_CATALOGUE', now, now),
                )
                _record_broker_server_event(c, p['id'], server_id, 'CREATE',
                                            {'server': label, 'company': company, 'account_mode': mode, 'source': 'MT5_CATALOGUE'})
            imported.append(label)
    status = catalogue_status(template or None)
    return {'imported': imported, 'count': len(imported), 'broker_brand': brand,
            'account_mode': mode, 'catalog_status': status['catalog_status'],
            'catalog_available': status['catalog_available'],
            'labels_readable': status['labels_readable'],
            'message': status['message']}


@app.patch('/v1/app/servers/{server_id}')
def update_broker_server(server_id: str, x: BrokerServerUpdate,
                         p: dict = Depends(require_app_token)):
    with tx(True) as c:
        row = c.execute('SELECT * FROM broker_servers WHERE id=? AND pairing_id=?',
                        (server_id, p['id'])).fetchone()
        if row is None:
            raise HTTPException(404, detail={'code': 'SERVER_NOT_FOUND', 'message': 'Server not found'})
        brand = row['broker_brand']
        server = _broker_server_label(brand, x.server) if x.server is not None else row['server']
        company = _broker_server_company(brand, x.company) if x.company is not None else row['company']
        mode = _broker_server_mode(x.account_mode) if x.account_mode is not None else row['account_mode']
        enabled = int(row['enabled'] if x.enabled is None else bool(x.enabled))
        try:
            c.execute(
                'UPDATE broker_servers SET server=?,company=?,account_mode=?,enabled=?,updated=? WHERE id=? AND pairing_id=?',
                (server, company, mode, enabled, time.time(), server_id, p['id']),
            )
        except sqlite3.IntegrityError:
            raise HTTPException(409, detail={'code': 'SERVER_EXISTS',
                                             'message': 'That server is already saved for this broker and mode'})
        _record_broker_server_event(c, p['id'], server_id, 'UPDATE',
                                    {'server': server, 'company': company, 'account_mode': mode, 'enabled': bool(enabled)})
        row = c.execute('SELECT * FROM broker_servers WHERE id=?', (server_id,)).fetchone()
    return _broker_server_json(row)


@app.delete('/v1/app/servers/{server_id}')
def delete_broker_server(server_id: str, p: dict = Depends(require_app_token)):
    with tx(True) as c:
        row = c.execute('SELECT * FROM broker_servers WHERE id=? AND pairing_id=?',
                        (server_id, p['id'])).fetchone()
        if row is None:
            raise HTTPException(404, detail={'code': 'SERVER_NOT_FOUND', 'message': 'Server not found'})
        c.execute('DELETE FROM broker_servers WHERE id=? AND pairing_id=?', (server_id, p['id']))
        _record_broker_server_event(c, p['id'], server_id, 'DELETE',
                                    {'server': row['server'], 'company': row['company'], 'account_mode': row['account_mode']})
    return {'deleted': True, 'id': server_id}


def _account_fernet():
    key = secret_value('CREDENTIALS_FERNET_KEY')
    if not key:
        raise HTTPException(503, detail={'code': 'CONFIGURATION_REQUIRED',
                                         'message': 'The encryption key is not configured'})
    try:
        return Fernet(key.encode())
    except Exception:
        raise HTTPException(503, detail={'code': 'CONFIGURATION_REQUIRED',
                                         'message': 'The encryption key is not configured'})


def _encrypt_text(fernet, value):
    return fernet.encrypt(str(value or '').encode()).decode()


def _decrypt_text(fernet, value):
    try:
        return fernet.decrypt((value or '').encode()).decode()
    except Exception:
        return ''


def _saved_account_json(row, fernet):
    return {
        'id': row['id'],
        'login': _decrypt_text(fernet, row['login_enc']),
        'server': _decrypt_text(fernet, row['server_enc']),
        'broker_brand': row['broker_brand'],
        'account_mode': row['account_mode'],
        'nickname': row['nickname'],
        'active': bool(row['active']),
        'revoked': bool(row['revoked']),
        'created': row['created'],
        'updated': row['updated'],
    }


def _host_apply_mt5_login(account_id):
    """Ask the Lightning host to restart MT5 with this saved account."""
    script = os.getenv('DESTINEDFX_MT5_LOGIN_SCRIPT', '').strip()
    if not script:
        candidate = Path(__file__).resolve().parents[1] / 'scripts' / 'lightning' / 'mt5_login.sh'
        script = str(candidate) if candidate.is_file() else ''
    if not script or not os.path.isfile(script):
        return False
    env = os.environ.copy()
    env['MT5_RESTART'] = '1'
    log_dir = Path(DB_PATH).resolve().parent / 'logs'
    log_dir.mkdir(parents=True, exist_ok=True)
    try:
        with open(log_dir / 'mt5-switch.log', 'ab') as log:
            subprocess.Popen(
                ['bash', script, '--account-id', str(account_id)],
                env=env, stdout=log, stderr=log, start_new_session=True,
            )
        return True
    except OSError:
        return False


def _mt5_login_proof(account_id, pairing_id):
    fernet = _account_fernet()
    with tx() as c:
        row = c.execute('SELECT * FROM saved_accounts WHERE id=? AND pairing_id=?',
                        (account_id, pairing_id)).fetchone()
    if row is None:
        raise HTTPException(404, detail={'code': 'ACCOUNT_NOT_FOUND', 'message': 'Saved account not found'})
    login = _decrypt_text(fernet, row['login_enc'])
    server = _decrypt_text(fernet, row['server_enc'])
    if not login:
        return {'proven': False, 'login': '', 'server': server, 'answer': 'The saved login cannot be read.'}
    prefix = Path(os.getenv('WINEPREFIX') or (Path.home() / '.wine'))
    roots = [prefix / 'drive_c' / 'Program Files', prefix / 'drive_c' / 'Program', prefix / 'drive_c']
    answer = ''
    for base in roots:
        if not base.is_dir():
            continue
        candidates = [base]
        try:
            candidates.extend(path for path in base.iterdir() if path.is_dir())
        except OSError:
            pass
        for terminal in candidates:
            logs = terminal / 'logs'
            if not logs.is_dir():
                continue
            for log in logs.glob('*.log'):
                try:
                    text = _read_mt5_log(log)
                except OSError:
                    continue
                for line in text.splitlines():
                    if login not in line:
                        continue
                    if re.search(r'authorized on|authorization succeeded|logged in as', line, re.I):
                        return {'proven': True, 'login': login, 'server': server,
                                'answer': line.strip()[:240]}
                    if re.search(r'invalid account|invalid password|account disabled|authorization failed|login failed|no connection', line, re.I):
                        answer = line.strip()[:240]
    return {'proven': False, 'login': login, 'server': server,
            'answer': answer or 'No authorization line for this login in the MT5 log yet.'}


_last_signal_notify = {}


def relay_terminal_signal(pairing_id, account, signal, account_mode):
    """Queue one notification for a real filled/accepted EA signal. Deduplicated."""
    if notifications is None or not isinstance(signal, dict):
        return 0
    state = str(signal.get('state') or '').strip().upper()
    if state not in {'ORDER_ACCEPTED', 'FILLED', 'PARTIALLY_FILLED', 'POSITION_OPENED'}:
        return 0
    key = str(signal.get('signal_key') or '').strip()
    if not key:
        key = '|'.join(str(signal.get(name) or '') for name in
                       ('symbol', 'direction', 'timeframe', 'entry', 'stop_loss', 'take_profit', 'position'))
    dedupe = f"terminal-signal:{pairing_id}:{key}"
    if dedupe in _last_signal_notify:
        return 0
    payload = {
        'login': (account or {}).get('login', ''),
        'server': (account or {}).get('server', ''),
        'account_mode': account_mode,
        'state': state,
        'symbol': signal.get('symbol', ''),
        'direction': signal.get('direction', ''),
        'timeframe': signal.get('timeframe', ''),
        'entry': signal.get('entry'),
        'stop_loss': signal.get('stop_loss'),
        'take_profit': signal.get('take_profit'),
        'position_id': signal.get('position', ''),
    }
    try:
        with tx(True) as c:
            queued = notifications.enqueue(c, pairing_id, 'TRADE_SIGNAL', payload, dedupe)
    except Exception:
        return 0
    if queued:
        _last_signal_notify[dedupe] = time.time()
    return queued


@app.get('/v1/app/accounts')
def list_saved_accounts(p: dict = Depends(require_app_token)):
    fernet = _account_fernet()
    with tx() as c:
        rows = c.execute('SELECT * FROM saved_accounts WHERE pairing_id=? ORDER BY created ASC',
                         (p['id'],)).fetchall()
    accounts = [_saved_account_json(row, fernet) for row in rows]
    return {'accounts': accounts, 'count': len(accounts)}


@app.post('/v1/app/accounts', status_code=201)
def create_saved_account(x: SavedAccountCreate, p: dict = Depends(require_app_token)):
    brand = str(x.broker_brand or '').strip().upper()
    if not _broker_brand_valid(brand):
        raise HTTPException(422, detail={'code': 'BROKER_BRAND_INVALID',
                                         'message': 'Enter a real broker name'})
    mode = _broker_server_mode(x.account_mode)
    if is_mt4_only_server(brand, x.server):
        raise HTTPException(422, detail={'code': 'PLATFORM_MT4_UNSUPPORTED',
            'message': f'{x.server} is an MT4 server and the DestinedFX terminal is MT5; an MT4 account cannot sign in here. Use an MT5 account and its exact server. Password was not stored.'})
    if mode_mismatch(x.server, mode):
        raise HTTPException(422, detail={'code': 'ACCOUNT_MODE_SERVER_MISMATCH',
            'message': f'{x.server} is not a {mode} server. Select the matching Demo/Live mode, or use the exact {mode} server from your broker account. Password was not stored.'})
    fernet = _account_fernet()
    account_id = str(uuid.uuid4())
    now = time.time()
    with tx(True) as c:
        c.execute(
            'INSERT INTO saved_accounts(id,pairing_id,login_enc,server_enc,password_enc,broker_brand,account_mode,nickname,active,revoked,created,updated) '
            'VALUES(?,?,?,?,?,?,?,?,0,0,?,?)',
            (account_id, p['id'], _encrypt_text(fernet, x.login), _encrypt_text(fernet, x.server),
             _encrypt_text(fernet, x.password), brand, mode, x.nickname.strip(), now, now),
        )
        row = c.execute('SELECT * FROM saved_accounts WHERE id=?', (account_id,)).fetchone()
    return _saved_account_json(row, fernet)


@app.patch('/v1/app/accounts/{account_id}')
def update_saved_account(account_id: str, x: SavedAccountUpdate,
                         p: dict = Depends(require_app_token)):
    fernet = _account_fernet()
    with tx(True) as c:
        row = c.execute('SELECT * FROM saved_accounts WHERE id=? AND pairing_id=?',
                        (account_id, p['id'])).fetchone()
        if row is None:
            raise HTTPException(404, detail={'code': 'ACCOUNT_NOT_FOUND', 'message': 'Saved account not found'})
        brand = row['broker_brand']
        if x.broker_brand is not None:
            brand = str(x.broker_brand or '').strip().upper()
            if not _broker_brand_valid(brand):
                raise HTTPException(422, detail={'code': 'BROKER_BRAND_INVALID',
                                                 'message': 'Enter a real broker name'})
        mode = _broker_server_mode(x.account_mode) if x.account_mode is not None else row['account_mode']
        nickname = row['nickname'] if x.nickname is None else x.nickname.strip()
        password_enc = row['password_enc']
        if x.password is not None:
            password_enc = _encrypt_text(fernet, x.password)
        c.execute(
            'UPDATE saved_accounts SET broker_brand=?,account_mode=?,nickname=?,password_enc=?,updated=? WHERE id=? AND pairing_id=?',
            (brand, mode, nickname, password_enc, time.time(), account_id, p['id']),
        )
        row = c.execute('SELECT * FROM saved_accounts WHERE id=?', (account_id,)).fetchone()
    return _saved_account_json(row, fernet)


@app.delete('/v1/app/accounts/{account_id}')
def delete_saved_account(account_id: str, p: dict = Depends(require_app_token)):
    with tx(True) as c:
        row = c.execute('SELECT * FROM saved_accounts WHERE id=? AND pairing_id=?',
                        (account_id, p['id'])).fetchone()
        if row is None:
            raise HTTPException(404, detail={'code': 'ACCOUNT_NOT_FOUND', 'message': 'Saved account not found'})
        c.execute('UPDATE saved_accounts SET revoked=1,active=0,updated=? WHERE id=? AND pairing_id=?',
                  (time.time(), account_id, p['id']))
    return {'deleted': True, 'id': account_id}


@app.post('/v1/app/accounts/{account_id}/switch')
def switch_saved_account(account_id: str, p: dict = Depends(require_app_token)):
    fernet = _account_fernet()
    with tx(True) as c:
        row = c.execute('SELECT * FROM saved_accounts WHERE id=? AND pairing_id=? AND revoked=0',
                        (account_id, p['id'])).fetchone()
        if row is None:
            raise HTTPException(404, detail={'code': 'ACCOUNT_NOT_FOUND', 'message': 'Saved account not found'})
        now = time.time()
        c.execute('UPDATE saved_accounts SET active=0,updated=? WHERE pairing_id=?', (now, p['id']))
        c.execute('UPDATE saved_accounts SET active=1,updated=? WHERE id=? AND pairing_id=?',
                  (now, account_id, p['id']))
        c.execute(
            'INSERT INTO managed_accounts(pairing_id,login_enc,server_enc,password_enc,access_type,revoked,account_mode,broker_brand,credential_generation) '
            'VALUES(?,?,?,?,?,0,?,?,?) '
            'ON CONFLICT(pairing_id) DO UPDATE SET login_enc=excluded.login_enc,server_enc=excluded.server_enc,'
            'password_enc=excluded.password_enc,access_type=excluded.access_type,revoked=0,'
            'account_mode=excluded.account_mode,broker_brand=excluded.broker_brand,'
            'credential_generation=excluded.credential_generation',
            (p['id'], row['login_enc'], row['server_enc'], row['password_enc'], 'MASTER',
             row['account_mode'], row['broker_brand'], uuid.uuid4().hex),
        )
    requested = _host_apply_mt5_login(account_id)
    global _active_mt5_status
    _active_mt5_status = {
        'broker_login': bool(requested),
        'proven': False,
        'login': _decrypt_text(fernet, row['login_enc']),
        'server': _decrypt_text(fernet, row['server_enc']),
        'account_mode': row['account_mode'],
    }
    return {'id': account_id, 'active': True, 'account_mode': row['account_mode'],
            'broker_brand': row['broker_brand'],
            'switch_status': 'REQUESTED' if requested else 'SAVED_ONLY',
            'mt5_restart_requested': bool(requested)}


@app.get('/v1/app/mt5/login-proof')
def mt5_login_proof(account_id: str = Query(..., min_length=1, max_length=128),
                    p: dict = Depends(require_app_token)):
    return _mt5_login_proof(account_id, p['id'])


@app.get('/v1/app/notifications')
def notification_status(p: dict = Depends(require_app_token)):
    if notifications is None:
        return {'configured': False, 'channels': [], 'missing': ['webhook', 'whatsapp', 'email']}
    return notifications.status()


@app.get('/v1/app/notifications/history')
def notification_history(limit: int = Query(default=50, ge=1, le=200),
                         p: dict = Depends(require_app_token)):
    if notifications is None:
        return {'events': [], 'count': 0}
    events = notifications.history(DB_PATH, p['id'], limit)
    return {'events': events, 'count': len(events)}


@app.post('/v1/app/notifications/test')
def notification_test(p: dict = Depends(require_app_token)):
    if notifications is None:
        raise HTTPException(503, detail={'code': 'NOTIFICATIONS_UNAVAILABLE',
                                         'message': 'Notifications are not available'})
    with tx(True) as c:
        queued = notifications.enqueue(c, p['id'], 'TEST', {'status': 'test'},
                                       f"test:{p['id']}:{int(time.time() * 1000)}")
    return {'queued': queued, 'channels': sorted(notifications.channels())}


@app.get('/v1/app/worker/status')
def worker_status(p: dict = Depends(require_app_token)):
    with tx() as c:
        managed = c.execute('SELECT * FROM managed_accounts WHERE pairing_id=?', (p['id'],)).fetchone()
        job = c.execute('SELECT * FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1',
                        (p['id'],)).fetchone()
        worker = c.execute('SELECT * FROM worker_identities ORDER BY last_seen DESC LIMIT 1').fetchone()
    return {
        'configured': bool(managed),
        'status': job['status'] if job else 'NOT_CONFIGURED',
        'worker_id': job['worker_id'] if job and job['worker_id'] else '',
        'worker_online': bool(worker and worker['status'] == 'ACTIVE'),
        'error_code': job['error_code'] if job else None,
        'error_message': job['error_message'] if job else None,
        'account_mode': managed['account_mode'] if managed else 'UNVERIFIED',
        'broker_brand': managed['broker_brand'] if managed else 'UNKNOWN',
    }


def safe_terminal_chart_timeframe(value):
    allowed={'M1','M5','M15','M30','H1','H4','D1','W1'}
    return value.strip().upper() if isinstance(value,str) and value.strip().upper() in allowed else ''


def safe_analyzer_market_symbol(value):
    if not isinstance(value,str):
        return ''
    symbol=value.strip()
    if not symbol or len(symbol)>32 or not re.fullmatch(r'[A-Za-z0-9._# -]{1,32}',symbol):
        return ''
    return symbol


def analyzer_feed_local_peer(request):
    peer=request.client.host if request.client else ''
    return peer in ('127.0.0.1','::1','localhost','172.30.250.1')


@app.get('/v1/analyzer/market-selection')
def analyzer_market_selection():
    with _ANALYZER_FEED_LOCK:
        return dict(_ANALYZER_MARKET_SELECTION)


@app.post('/v1/analyzer/market-selection')
def set_analyzer_market_selection(x:AnalyzerMarketSelection):
    # Selection is only a read-only symbol/timeframe subscription, never an execution command.
    with _ANALYZER_FEED_LOCK:
        _ANALYZER_MARKET_SELECTION['symbol']=x.symbol
        _ANALYZER_MARKET_SELECTION['timeframe']=x.timeframe
    return {'accepted':True,'symbol':x.symbol,'timeframe':x.timeframe}


def _apply_analyzer_market_heartbeat(x, now_ms):
    if x.terminal_connected:
        account_identity_sha256=hashlib.sha256(
            f'{x.account_login}|{x.account_server}|{x.account_mode}'.encode('utf-8')
        ).hexdigest()
        accepted_quotes=fresh_terminal_broker_quotes(
            {'broker_quotes':[row.model_dump() for row in x.broker_quotes]},now_ms
        )[:128]
        accepted_candles=fresh_terminal_broker_candles(
            {'broker_candles':[row.model_dump() for row in x.broker_candles]},now_ms
        )[:8000]
        symbols=[]
        seen=set()
        for value in x.symbols:
            symbol=safe_analyzer_market_symbol(value)
            if symbol and symbol.upper() not in seen:
                seen.add(symbol.upper())
                symbols.append(symbol)
    else:
        account_identity_sha256=''
        accepted_quotes=[]
        accepted_candles=[]
        symbols=[]
    with _ANALYZER_FEED_LOCK:
        _ANALYZER_FEED_STATE.update({
            'heartbeat_at_ms':now_ms,
            'terminal_connected':bool(x.terminal_connected),
            'account_identity_sha256':account_identity_sha256,
            'symbols':symbols,
            'broker_quotes':accepted_quotes,
            'broker_candles':accepted_candles,
        })
    return len(accepted_quotes), len(accepted_candles)


ANALYZER_FEED_FILE_NAME='destinedfx_analyzer_feed.json'


def _analyzer_feed_file_paths():
    explicit=os.getenv('DESTINEDFX_ANALYZER_FEED_FILE','').strip()
    if explicit:
        yield Path(explicit)
    prefix=os.getenv('WINEPREFIX','').strip()
    if not prefix:
        return
    base=Path(prefix)/'drive_c'
    patterns=(
        f'Program*/MQL5/Files/{ANALYZER_FEED_FILE_NAME}',
        f'Program*/*/MQL5/Files/{ANALYZER_FEED_FILE_NAME}',
        f'Program Files/*/MQL5/Files/{ANALYZER_FEED_FILE_NAME}',
        f'Program Files (x86)/*/MQL5/Files/{ANALYZER_FEED_FILE_NAME}',
        f'Program-*/MQL5/Files/{ANALYZER_FEED_FILE_NAME}',
        f'users/*/AppData/Roaming/MetaQuotes/Terminal/*/MQL5/Files/{ANALYZER_FEED_FILE_NAME}',
    )
    seen=set()
    for pattern in patterns:
        try:
            matches=base.glob(pattern)
        except OSError:
            continue
        for path in matches:
            key=str(path)
            if key not in seen:
                seen.add(key)
                yield path


def _load_analyzer_file_feed(now_ms=None):
    """Read the EA's local MQL5\\Files fallback when WebRequest is blocked."""
    now_ms=int(time.time()*1000) if now_ms is None else int(now_ms)
    best=None
    for path in _analyzer_feed_file_paths():
        try:
            stat_result=path.stat()
            age_ms=now_ms-int(stat_result.st_mtime*1000)
            if age_ms < -BROKER_QUOTE_FUTURE_SKEW_MS or age_ms > BROKER_QUOTE_MAX_AGE_MS:
                continue
            payload=json.loads(path.read_text(encoding='utf-8'))
            if not isinstance(payload,dict):
                continue
            beat=AnalyzerMarketHeartbeat(**payload)
        except (OSError,ValueError,TypeError,json.JSONDecodeError):
            continue
        if best is None or stat_result.st_mtime > best[0]:
            best=(stat_result.st_mtime,beat)
    if best is None:
        return False
    heartbeat_ms=int(best[0]*1000)
    with _ANALYZER_FEED_LOCK:
        current_ms=_ANALYZER_FEED_STATE.get('heartbeat_at_ms',0)
    if heartbeat_ms <= current_ms:
        return False
    _apply_analyzer_market_heartbeat(best[1],now_ms)
    return True


@app.post('/v1/analyzer/market-heartbeat')
def analyzer_market_heartbeat(x:AnalyzerMarketHeartbeat, request:Request):
    if not analyzer_feed_local_peer(request):
        raise HTTPException(403,detail={'code':'ANALYZER_FEED_LOCAL_PUBLISHER_ONLY',
                                        'message':'Market data must be published by the local MT5 terminal'})
    now_ms=int(time.time()*1000)
    quote_count,candle_count=_apply_analyzer_market_heartbeat(x,now_ms)
    if x.terminal_connected:
        log_ea_connected('analyzer', x.account_login, x.account_server, x.account_mode, 'READY')
    return {'accepted':True,'received_at_ms':now_ms,
            'quote_count':quote_count,'candle_count':candle_count}


def _load_trader_claim_market_feed(now_ms):
    """Fall back to the Trader EA file claim when no Analyzer feed EA runs.

    Only one expert attaches via MT5 StartUp (DestinedFXTraderEA), so
    destinedfx_analyzer_feed.json is never written on the live terminal
    while destinedfx_claim.json carries fresh quotes/candles/scanner.
    /v1/app/state already treats the validated claim as the terminal
    heartbeat under Wine; market-state must do the same or it reports
    disconnected/empty while health shows AUTHORIZED. Identity is
    validated by file_bridge.claim_state against the configured profile
    (login/server/mode/broker + 15s freshness) before anything is used.
    """
    try:
        profile_path=os.getenv('DESTINEDFX_FILE_BRIDGE_PROFILE',os.path.join(HOST_CONTROL_DIR,'ea_file_bridge.json'))
        for profile in file_bridge.load_profiles(profile_path):
            claim=file_bridge.claim_state(profile)
            if not claim.get('connected') or claim.get('balance') is None:
                continue
            age=claim.get('heartbeat_age_seconds')
            if age is None or age*1000>BROKER_QUOTE_MAX_AGE_MS:
                continue
            beat=AnalyzerMarketHeartbeat(
                terminal_connected=True,
                account_login=str(claim.get('login') or ''),
                account_server=str(claim.get('server') or ''),
                account_mode=str(claim.get('account_mode') or ''),
                symbols=[str(s) for s in (claim.get('symbols') or [])][:128],
                # EA quotes also carry forex-gate spec fields; keep only
                # the heartbeat model's fields (extra=forbid) either way.
                broker_quotes=[{k:v for k,v in q.items() if k in TerminalQuote.model_fields}
                               for q in (claim.get('broker_quotes') or [])[:128]
                               if isinstance(q,dict)],
                broker_candles=[{k:v for k,v in c.items() if k in TerminalCandle.model_fields}
                                for c in (claim.get('broker_candles') or [])[:8000]
                                if isinstance(c,dict)],
            )
            _apply_analyzer_market_heartbeat(beat,now_ms)
            return True
    except Exception:
        return False
    return False


@app.get('/v1/analyzer/market-state')
def analyzer_market_state():
    now_ms=int(time.time()*1000)
    if not _load_analyzer_file_feed(now_ms):
        with _ANALYZER_FEED_LOCK:
            heartbeat_at=_ANALYZER_FEED_STATE.get('heartbeat_at_ms',0)
        if not (isinstance(heartbeat_at,int) and 0<=now_ms-heartbeat_at<=BROKER_QUOTE_MAX_AGE_MS
                and _ANALYZER_FEED_STATE.get('terminal_connected') is True):
            _load_trader_claim_market_feed(now_ms)
    with _ANALYZER_FEED_LOCK:
        state={key:(list(value) if isinstance(value,list) else value)
               for key,value in _ANALYZER_FEED_STATE.items()}
        selection=dict(_ANALYZER_MARKET_SELECTION)
    heartbeat_at=state.get('heartbeat_at_ms',0)
    age_ms=now_ms-heartbeat_at if isinstance(heartbeat_at,int) and heartbeat_at>0 else None
    heartbeat_fresh=bool(age_ms is not None and 0<=age_ms<=BROKER_QUOTE_MAX_AGE_MS)
    connected=bool(heartbeat_fresh and state.get('terminal_connected') is True)
    quotes=fresh_terminal_broker_quotes({'broker_quotes':state.get('broker_quotes',[])},now_ms) if connected else []
    candles=fresh_terminal_broker_candles({'broker_candles':state.get('broker_candles',[])},now_ms) if connected else []
    symbols=state.get('symbols',[]) if connected else []
    return {
        'connected':connected,
        'terminal_connected':bool(state.get('terminal_connected')),
        'heartbeat_fresh':heartbeat_fresh,
        'heartbeat_age_seconds':None if age_ms is None else max(0,int(age_ms/1000)),
        'account_identity_sha256':state.get('account_identity_sha256','') if connected else '',
        'symbols':symbols,
        'broker_quotes':quotes,
        'broker_candles':candles,
        'selected_symbol':selection.get('symbol',''),
        'selected_timeframe':selection.get('timeframe','M15'),
        'error_message':'' if connected else 'MT5 not connected',
    }


@app.post('/v1/app/pairing/verify')
def verify_app_pairing(body:dict, authorization:str|None=Header(default=None)):
    """Verify that a one-time terminal claim code belongs to the authenticated app token."""
    pairing=auth(authorization,'app')
    code=body.get('pairing_code')
    if (not isinstance(code,str) or len(code)>200 or
            not re.fullmatch(r'[A-Za-z0-9_-]{8,200}',code)):
        raise HTTPException(422,detail={'code':'PAIRING_CODE_INVALID','message':'A valid pairing code is required'})
    if not hmac.compare_digest(pairing['code_hash'],digest(code)):
        raise HTTPException(401,detail={'code':'PAIRING_CODE_MISMATCH','message':'Pairing code does not belong to this app token'})
    claimed=bool(pairing['consumed'])
    expired=not claimed and float(pairing['expires'])<=time.time()
    return {
        'pairing_id':pairing['id'],
        'pairing_code_status':'CLAIMED' if claimed else ('EXPIRED' if expired else 'AVAILABLE'),
        'terminal_claimed':claimed,
        'expires_at':iso(datetime.fromtimestamp(float(pairing['expires']),timezone.utc)),
        'app_token_authenticated':True,
    }


@app.get('/v1/app/state')
def state(authorization:str|None=Header(default=None)):
    # Passive state polling must not keep an idle engine awake indefinitely.
    p=auth(authorization,'app'); beat=json.loads(p['heartbeat']) if p['heartbeat'] else None
    age=max(0,int(time.time()-datetime.fromisoformat(beat['timestamp'].replace('Z','+00:00')).timestamp())) if beat else None
    online=bool(beat and age is not None and age<=STALE)
    if not online:
        # EA WebRequest blocked under Wine: fresh validated file claim is the
        # terminal heartbeat, same fallback discovery registration uses.
        try:
            profile_path=os.getenv('DESTINEDFX_FILE_BRIDGE_PROFILE',os.path.join(HOST_CONTROL_DIR,'ea_file_bridge.json'))
            for profile in file_bridge.load_profiles(profile_path):
                claim=file_bridge.claim_state(profile)
                if claim.get('connected') and claim.get('balance') is not None:
                    beat={'timestamp':iso(),'state':claim.get('ea_state') if claim.get('ea_state') in ('READY','RUNNING','PAUSED','STOPPED','ERROR') else 'READY','terminal_connected':True,
                          'trade_allowed':bool(claim.get('trade_allowed')),
                          'account':{'login':claim.get('login'),'server':claim.get('server'),
                                     'company':claim.get('company') or '','currency':claim.get('currency') or '',
                                     'account_mode':claim.get('account_mode') or claim.get('mode'),
                                     'balance':claim.get('balance'),'equity':claim.get('equity'),
                                     'margin':claim.get('margin') if claim.get('margin') is not None else 0,'free_margin':claim.get('free_margin') if claim.get('free_margin') is not None else claim.get('equity'),'margin_level':claim.get('margin_level'),'leverage':claim.get('leverage'),'profit_today':claim.get('profit')},'sizing':claim.get('sizing') or {},
                          'configuration':{'symbols':claim.get('symbols') or [],'risk_percent':claim.get('risk_percent'),'max_concurrent_positions':claim.get('max_concurrent_positions') or 0,'scan_only':claim.get('scan_only') is True},'last_signal':None,'last_error':claim.get('last_error') or '',
                          'open_positions':claim.get('positions') or [],'active_orders':claim.get('orders') or [],'closed_deals':claim.get('closed_deals') or [],'history_scope':claim.get('history_scope') or 'BOT_MANAGED_MAGIC_90D_MAX100','managed_positions':claim.get('managed_positions') or 0,'live_lease_valid':bool(claim.get('live_lease_valid')),
                          'news_verdict':{'status':'UNKNOWN','detail':'NEWS UNKNOWN: file-claim heartbeat'},
                          'active_chart_symbol':'','active_chart_timeframe':'M15',
                          'broker_quotes':claim.get('broker_quotes') or [],'broker_candles':[],'scanner':claim.get('scanner') or {}}
                    age=int(claim.get('heartbeat_age_seconds') or 0); online=True
                    break
        except Exception:
            pass
    with tx() as c: cmd=c.execute('SELECT * FROM commands WHERE pairing_id=? ORDER BY id DESC LIMIT 1',(p['id'],)).fetchone()
    last_command=None
    if cmd:
        ack=json.loads(cmd['ack']) if cmd['ack'] else None
        last_command={'id':cmd['id'],'request_id':cmd['request_id'],'action':cmd['action'],'status':'ACKNOWLEDGED' if ack else 'QUEUED',**(ack or {})}
        if cmd['action'] in DESTRUCTIVE_ACTIONS:
            with tx() as c:
                items=c.execute('SELECT ticket,ack_status,message,operational_status,remaining_volume,target_volume FROM command_items WHERE command_id=? ORDER BY rowid',(cmd['id'],)).fetchall()
            last_command['results']=[{'ticket':i['ticket'],'status':'REJECTED' if i['ack_status']=='REJECTED' else ('APPLIED' if i['operational_status']=='CONFIRMED' else ('PARTIAL' if i['operational_status']=='PARTIAL' else ('UNKNOWN' if i['ack_status']=='UNKNOWN' else 'PENDING'))),'ack_status':i['ack_status'] or 'PENDING','operational_status':i['operational_status'],'target_volume':i['target_volume'],'remaining_volume':i['remaining_volume'],'message':('Target absence confirmed by subsequent terminal evidence' if i['operational_status']=='CONFIRMED' else ('Partial result reconciled against fresh terminal volume' if i['operational_status']=='PARTIAL' else i['message']))} for i in items]
    with tx() as c:
        m=c.execute('SELECT access_type,revoked,account_mode,broker_brand,login_enc,server_enc,credential_generation FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
        job=c.execute('SELECT status,error_code,error_message FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1',(p['id'],)).fetchone()
    managed=None
    identity_verified=False
    actual=None
    if m:
        actual=fresh_heartbeat(p); worker_ready=bool(job and job['status']=='READY')
        if not actual and online and beat and beat.get('terminal_connected'):
            actual=beat  # file-claim heartbeat is the terminal evidence under Wine
        claimed=json.loads(p['account']) if p['account'] else {}
        fernet,_=managed_config()
        expected_login=fernet.decrypt(m['login_enc']).decode()
        expected_server=fernet.decrypt(m['server_enc']).decode()
        acct=(actual or {}).get('account') or {}
        identity_verified=bool(actual and m['account_mode'] in ('DEMO','LIVE') and acct and str(acct.get('login'))==str(expected_login) and acct.get('server')==expected_server and acct.get('account_mode')==m['account_mode'] and acct.get('company') and (not claimed or all(not claimed.get(k) or acct.get(k)==claimed.get(k) for k in ('login','server','company','account_mode'))))
        broker_identity_verified=bool(actual and actual.get('account') and broker_company_matches(m['broker_brand'], actual['account'].get('company','')) and broker_server_matches(m['broker_brand'], expected_server, actual['account'].get('server','')))
        app_status='READY' if identity_verified and worker_ready and execution_state_eligible(actual) else ('STALE' if worker_ready and p['heartbeat'] else ('AUTHENTICATING' if worker_ready else (job['status'] if job else 'QUEUED')))
        live_auth=live_authorization_valid(p,m,actual) if m['account_mode']=='LIVE' else False
        managed={'status':app_status,'worker_status':job['status'] if job else 'NOT_CONFIGURED','access_type':m['access_type'],'account_mode':m['account_mode'],'broker_brand':m['broker_brand'],'requested_login':expected_login,'requested_server':expected_server,'terminal_fresh':bool(actual),'account_identity_verified':identity_verified,'broker_identity_verified':broker_identity_verified,'execution_state_eligible':execution_state_eligible(actual),'news_ready':heartbeat_news_clear(actual),'live_authorized':live_auth,'live_authorized_until':iso(datetime.fromtimestamp(p['live_authorized_until'],timezone.utc)) if p['live_authorized_until'] else None,'trade_allowed':bool(actual and actual.get('trade_allowed')),'error_code':job['error_code'] if job else None,'error_message':job['error_message'] if job else None}
        if actual:
            with tx(True) as c: ingest_trade_ledger(c,p['id'],m['account_mode'],actual,time.time())
    risk_controls=live_risk_controls(actual)
    terminal_data_verified = bool(online and beat and beat.get('terminal_connected') is True and actual and
                                 identity_verified and broker_identity_verified)
    engine_status = read_status(HOST_CONTROL_DIR)
    engine_idle_status = str(engine_status.get('status','UNKNOWN')).upper()
    engine_idle_timeout_seconds = max(120, min(86400, int(
        engine_status.get('idle_timeout_seconds') or os.getenv('DESTINEDFX_AUTO_SLEEP_IDLE_SECONDS','120')
    )))
    engine_idle_elapsed_seconds = max(0, int(engine_status.get('idle_seconds') or 0))
    engine_idle_remaining_seconds = (
        max(0, engine_idle_timeout_seconds-engine_idle_elapsed_seconds)
        if engine_idle_status in ('RUNNING','STARTING') else None
    )
    broker_quotes = fresh_terminal_broker_quotes(beat) if terminal_data_verified else []
    broker_candles = fresh_terminal_broker_candles(beat) if terminal_data_verified else []
    state_account = beat.get('account') if online and isinstance(beat,dict) else None
    def positive_account_metric(value):
        return isinstance(value,(int,float)) and not isinstance(value,bool) and math.isfinite(float(value)) and float(value)>0
    account_balance_available = bool(
        isinstance(state_account,dict) and
        positive_account_metric(state_account.get('balance')) and
        positive_account_metric(state_account.get('equity'))
    )
    connection_error = None
    if online and not account_balance_available:
        connection_error = {
            'code':'ACCOUNT_BALANCE_UNAVAILABLE',
            'message':'The authenticated terminal did not provide a finite positive balance and equity snapshot; quote display may continue, but order execution remains blocked.'
        }
    result={'pairing_id':p['id'],'management_identity_bound':bool(p['owner_subject'] and p['owner_tenant']),'host_profile':HOST_PROFILE,'idle_timeout_seconds':HOST_IDLE_TIMEOUT_SECONDS,'host_started_at_epoch_seconds':HOST_STARTED_AT_EPOCH_SECONDS,**host_lifecycle_state(),'engine_idle_status':engine_idle_status,'engine_idle_timeout_seconds':engine_idle_timeout_seconds,'engine_idle_remaining_seconds':engine_idle_remaining_seconds,'pairing_status':'PAIRED' if p['consumed'] else 'PAIRING','terminal_online':online,'heartbeat_age_seconds':age,'heartbeat_stale_seconds':STALE,'ea_state':beat['state'] if online else 'OFFLINE','terminal_connected':beat['terminal_connected'] if online else False,'trade_allowed':beat['trade_allowed'] if online else False,'account':beat['account'] if online else None,'account_balance_available':account_balance_available,'connection_error':connection_error,'execution_storage_durable':durable_execution_enabled(),'account_identity_verified':identity_verified,'broker_identity_verified':broker_identity_verified if m else False,'configuration':beat['configuration'] if online else {},'risk_controls':risk_controls,'news_verdict':beat.get('news_verdict',{'status':'UNKNOWN','detail':'NEWS UNKNOWN: authenticated verdict unavailable'}) if online else {'status':'UNKNOWN','detail':'NEWS UNKNOWN: terminal heartbeat unavailable'},'last_signal':beat['last_signal'] if online else None,'last_error':beat['last_error'] if online else ('Terminal heartbeat is stale or missing' if p['heartbeat'] else ''),'open_positions':beat['open_positions'] if online else None,'active_orders':beat.get('active_orders',[]) if online else None,'closed_deals':beat['closed_deals'] if online else None,'history_scope':beat.get('history_scope','BOT_MANAGED_MAGIC_90D_MAX100') if online else None,'managed_positions':beat.get('managed_positions') if online else None,'live_lease_valid':bool(beat.get('live_lease_valid')) if online else False,'last_heartbeat_at':beat['timestamp'] if beat else None,'last_command':last_command,'broker_quotes':broker_quotes,'broker_candles':broker_candles,'active_chart_symbol':safe_terminal_chart_symbol(beat.get('active_chart_symbol')) if terminal_data_verified else '', 'active_chart_timeframe':safe_terminal_chart_timeframe(beat.get('active_chart_timeframe')) if terminal_data_verified else '', 'broker_quote_stale_ms':BROKER_QUOTE_MAX_AGE_MS,'sizing':beat.get('sizing') or {} if online else {},'scanner':beat.get('scanner') or {} if online else {},'wait_reason':(beat.get('scanner') or {}).get('reason','') if online else ''}
    if managed is not None: result['managed_execution']=managed
    return result


@app.get('/mt5/status')
def mt5_status(authorization:str|None=Header(default=None)):
    """Small authenticated status surface used by the APK pairing gate.

    The full state endpoint stays the source of quotes and positions. This
    endpoint exposes only the exact fields needed to decide whether the
    already-authorized terminal is usable.
    """
    current=state(authorization)
    account=current.get('account') if isinstance(current.get('account'),dict) else {}
    managed=current.get('managed_execution') if isinstance(current.get('managed_execution'),dict) else {}
    return {
        'status':'ok',
        'pairing_id':current.get('pairing_id'),
        'login':str(account.get('login') or ''),
        'server':str(account.get('server') or ''),
        'account_mode':str(account.get('account_mode') or managed.get('account_mode') or ''),
        'broker_brand':str(managed.get('broker_brand') or ''),
        'connected':bool(current.get('terminal_online') and current.get('terminal_connected')),
        'terminal_online':bool(current.get('terminal_online')),
        'trade_allowed':bool(current.get('trade_allowed')),
        'heartbeat_age_seconds':current.get('heartbeat_age_seconds'),
        'last_heartbeat_at':current.get('last_heartbeat_at'),
    }


@app.get('/account/live')
def live_account(authorization:str|None=Header(default=None)):
    """Return only the current authenticated MT5 EA account heartbeat; never synthesize metrics."""
    p=auth(authorization,'app')
    with tx() as c:
        managed=c.execute(
            'SELECT access_type,revoked,account_mode,broker_brand,login_enc,server_enc FROM managed_accounts WHERE pairing_id=?',
            (p['id'],)
        ).fetchone()
        job=c.execute(
            "SELECT status,error_code,error_message FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1",
            (p['id'],)
        ).fetchone()
    if not managed or managed['revoked'] or managed['account_mode'] not in ('DEMO','LIVE'):
        raise HTTPException(409,detail={'code':'MANAGED_ACCOUNT_NOT_READY','message':'A verified managed MT5 account is required'})
    if managed['account_mode']=='LIVE':
        require_main_live_execution()
    if job and job['status']=='FAILED':
        error_code=str(job['error_code'] or 'MT5_LOGIN_FAILED')[:64]
        error_message=str(job['error_message'] or 'MT5 login failed; reconnecting is blocked until the cause is corrected')[:160]
        raise HTTPException(409,detail={
            'code':error_code,
            'message':error_message,
            'worker_status':'FAILED',
            'retryable':error_code in ('NO_CONNECTION','TERMINAL_OFFLINE'),
        })
    beat=fresh_heartbeat(p)
    if not beat:
        raise HTTPException(503,detail={'code':'MT5_HEARTBEAT_STALE','message':'Waiting for a fresh authenticated MT5 account heartbeat; reconnecting automatically'})
    if not execution_state_eligible(beat) or not terminal_identity_matches(p,managed['account_mode'],beat):
        raise HTTPException(409,detail={'code':'MT5_ACCOUNT_IDENTITY_UNVERIFIED','message':'The live MT5 heartbeat does not match the selected account identity'})
    fernet,_=managed_config()
    expected_server=fernet.decrypt(managed['server_enc']).decode()
    account=beat.get('account') if isinstance(beat.get('account'),dict) else {}
    if (not broker_company_matches(managed['broker_brand'],account.get('company',''))
            or not broker_server_matches(managed['broker_brand'],expected_server,account.get('server',''))):
        raise HTTPException(409,detail={'code':'MT5_BROKER_IDENTITY_UNVERIFIED','message':'The broker-reported company or server failed verification'})
    if not job or job['status']!='READY':
        raise HTTPException(503,detail={'code':'MT5_WORKER_NOT_READY','message':'The authenticated MT5 worker is not READY'})
    def metric(key,allow_zero=False):
        value=account.get(key)
        valid=(isinstance(value,(int,float)) and not isinstance(value,bool)
               and math.isfinite(float(value)) and (float(value)>=0 if allow_zero else float(value)>0))
        return float(value) if valid else None
    balance=metric('balance')
    equity=metric('equity')
    margin=metric('margin',True)
    free_margin=metric('free_margin',True)
    margin_level=metric('margin_level',True)
    if any(value is None for value in (balance,equity,margin,free_margin,margin_level)):
        raise HTTPException(503,detail={'code':'ACCOUNT_BALANCE_UNAVAILABLE','message':'The MT5 terminal did not report a complete finite balance/equity/margin snapshot'})
    age=max(0,int(time.time()-datetime.fromisoformat(beat['timestamp'].replace('Z','+00:00')).timestamp()))
    positions=beat.get('open_positions')
    orders=beat.get('active_orders')
    if not isinstance(positions,list) or not isinstance(orders,list):
        raise HTTPException(503,detail={'code':'MT5_POSITION_SNAPSHOT_UNAVAILABLE','message':'Open positions and active orders were not fully reported by MT5'})
    payload={
        'success':True,
        'source':'authenticated_mt5_ea_heartbeat',
        'fresh':True,
        'heartbeat_age_seconds':age,
        'heartbeat_stale_seconds':STALE,
        'last_heartbeat':beat['timestamp'],
        'account_mode':managed['account_mode'],
        'login':account.get('login'),
        'server':account.get('server'),
        'company':account.get('company'),
        'currency':account.get('currency'),
        'balance':balance,
        'equity':equity,
        'margin':margin,
        'free_margin':free_margin,
        'margin_level':margin_level,
        'leverage':account.get('leverage'),
        'open_positions':positions,
        'active_orders':orders,
        'open_position_count':len(positions),
        'active_order_count':len(orders),
    }
    return JSONResponse(content=payload,headers={'Cache-Control':'no-store','Pragma':'no-cache'})


def _require_pairing_owner(p, assertion):
    if not assertion:
        raise HTTPException(401,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED','message':'Re-authenticate as the owner before controlling this Codespace'})
    identity=_management_identity_claims(assertion)
    if (not p.get('owner_subject') or not p.get('owner_tenant') or
        identity.get('sub') != p['owner_subject'] or identity.get('tenant_id') != p['owner_tenant']):
        raise HTTPException(403,detail={'code':'MANAGEMENT_IDENTITY_MISMATCH','message':'Only the management user that owns this Bridge pairing may control the Codespace'})

def run_stop_script_preflight():
    """Require an explicit read-only acknowledgement from the real local stop.sh."""
    root=Path(__file__).resolve().parents[1]
    script=root/'deploy'/'codespaces'/'stop.sh'
    if not script.is_file():
        return False
    env=os.environ.copy()
    env['BRIDGE_DB_PATH']=str(DB_PATH)
    env.setdefault('DESTINEDFX_CODESPACES_STATE_DIR',str(Path(HOST_CONTROL_DIR).parent))
    try:
        result=subprocess.run(
            ['bash',str(script),'--preflight'],
            cwd=str(root),
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=20,
            check=False,
        )
    except (OSError,subprocess.SubprocessError):
        return False
    expected='PASS: STOP PREFLIGHT acknowledged by stop.sh; no services or trading processes were stopped.'
    return result.returncode==0 and expected in result.stdout


@app.post('/v1/app/github/revoke')
def revoke_github_app_authorization(
    x:GitHubTokenRevoke,
    authorization:str|None=Header(default=None),
    x_management_identity:str|None=Header(default=None)
):
    """Revoke the owner's GitHub App user token without shipping the App secret to Android."""
    p=auth(authorization,'app')
    _require_pairing_owner(p,x_management_identity)
    if not x.access_token.startswith('ghu_') or any(ord(ch)<32 or ord(ch)==127 for ch in x.access_token):
        raise HTTPException(422,detail={'code':'GITHUB_TOKEN_INVALID','message':'Only a GitHub App user access token can be revoked here'})
    client_id=os.getenv('CODESPACES_GITHUB_CLIENT_ID','').strip()
    client_secret=os.getenv('CODESPACES_GITHUB_CLIENT_SECRET','').strip()
    if not client_id or not client_secret:
        raise HTTPException(503,detail={
            'code':'GITHUB_REVOCATION_NOT_CONFIGURED',
            'message':'Remote revocation is not configured on this Bridge. Open GitHub Settings and revoke the app authorization there; local tokens have not been changed.',
        })
    if len(client_id)>128 or len(client_secret)>4096:
        raise HTTPException(503,detail={'code':'GITHUB_REVOCATION_NOT_CONFIGURED','message':'GitHub App revocation configuration is invalid'})
    credentials=base64.b64encode((client_id+':'+client_secret).encode()).decode()
    body=json.dumps({'access_token':x.access_token},separators=(',',':')).encode()
    url='https://api.github.com/applications/'+quote(client_id,safe='')+'/grant'
    req=urllib.request.Request(url,data=body,headers={
        'Authorization':'Basic '+credentials,
        'Accept':'application/vnd.github+json',
        'X-GitHub-Api-Version':'2026-03-10',
        'Content-Type':'application/json',
        'User-Agent':'DestinedFX-Bridge',
    },method='DELETE')
    try:
        with urllib.request.urlopen(req,timeout=8) as response:
            if response.status not in (200,204):
                raise HTTPException(503,detail={'code':'GITHUB_REVOCATION_FAILED','message':'GitHub did not confirm token revocation'})
    except urllib.error.HTTPError as error:
        # Do not include response body, token, secret or Basic header in logs or API output.
        if error.code in (401,403,404,422):
            raise HTTPException(409,detail={'code':'GITHUB_REVOCATION_REJECTED','message':'GitHub rejected the revocation request; check App configuration and token validity'}) from None
        raise HTTPException(503,detail={'code':'GITHUB_REVOCATION_FAILED','message':'GitHub revocation service is temporarily unavailable'}) from None
    except HTTPException:
        raise
    except Exception:
        raise HTTPException(503,detail={'code':'GITHUB_REVOCATION_FAILED','message':'GitHub revocation service is unavailable'}) from None
    return {'revoked':True}


@app.post('/v1/app/host/activity')
def app_host_activity(authorization:str|None=Header(default=None)):
    auth(authorization,'app')
    touch_activity(HOST_CONTROL_DIR)
    return {'status':'ACTIVE','host_profile':HOST_PROFILE}


@app.get('/host-status')
@app.get('/v1/app/host/status')
def app_host_status(authorization:str|None=Header(default=None)):
    auth(authorization,'app')
    with tx() as c:
        shutdown_prepared = _host_stop_prepared(c)
    isolation=linux_slot_isolation(linux_host_report()) if LINUX_HOST_MODE else {'enabled':False,'ready':True,'active_slots':0,'max_slots':0}
    return {'host_profile':HOST_PROFILE,'shutdown_prepared':shutdown_prepared,
            'slot_isolation':isolation,**host_lifecycle_state(),**read_status(HOST_CONTROL_DIR)}


def _host_token_ok(request: Request, supplied: str | None) -> bool:
    expected = secret_value('WORKER_BOOTSTRAP_TOKEN') or secret_value('WORKER_TOKEN')
    if not expected or len(expected) < 32 or not supplied:
        return False
    return hmac.compare_digest(expected, supplied.strip())


def _host_profile_parts(profile: str) -> tuple[str, str] | None:
    match = re.fullmatch(r'(FBS|EXNESS|ICMARKETS|HFM|DERIV|XS)_(DEMO|LIVE)', str(profile or '').strip().upper())
    return (match.group(1), match.group(2)) if match else None


def _host_pairing_code(profile: str, pairing_id: str | None = None, force: bool = False) -> dict:
    """Return a fresh one-use claim code for this app pairing.

    Host-local only: the caller must present WORKER_BOOTSTRAP_TOKEN. The app
    keeps its existing app token; this only lets the local EA claim the same
    pairing without copying a code from the phone. When the app calls the
    START endpoint, its exact pairing_id is used, so manual pairings work too.
    force=True replaces a stale terminal token after a Wine/MT5 restart.
    """
    parts = _host_profile_parts(profile)
    if parts is None:
        raise HTTPException(422, detail={'code': 'PROFILE_INVALID', 'message': 'A supported broker and mode are required'})
    now_epoch = time.time()
    with tx(True) as c:
        if pairing_id:
            row = c.execute('SELECT id AS pairing_id, terminal_hash FROM pairings WHERE id=? AND revocation_pending=0',
                            (pairing_id,)).fetchone()
        else:
            row = c.execute(
                """SELECT a.pairing_id, p.terminal_hash
                   FROM auto_pairings a JOIN pairings p ON p.id = a.pairing_id
                   WHERE a.profile_key = ? AND p.revocation_pending = 0
                   ORDER BY a.updated DESC LIMIT 1""",
                (parts[0] + '_' + parts[1],),
            ).fetchone()
            if not row:
                host_pairing_id = str(_read_pairing_state().get('pairing_id') or '')
                if host_pairing_id:
                    row = c.execute(
                        'SELECT id AS pairing_id, terminal_hash FROM pairings WHERE id=? AND revocation_pending=0',
                        (host_pairing_id,),
                    ).fetchone()
        if not row:
            raise HTTPException(404, detail={'code': 'AUTO_PAIRING_NOT_FOUND',
                'message': 'Open the app, connect this broker/mode once, then retry'})
        if row['terminal_hash'] and not force:
            raise HTTPException(409, detail={'code': 'TERMINAL_ALREADY_CLAIMED',
                'message': 'This pairing already has a terminal token; use the app START button to force a fresh claim'})
        code = secrets.token_urlsafe(12)
        expires = now_epoch + 600.0
        c.execute('UPDATE pairings SET code_hash=?,expires=?,consumed=0,terminal_hash=NULL,terminal_id=NULL,instance_id=NULL,account=NULL,heartbeat=NULL WHERE id=?',
                  (digest(code), expires, row['pairing_id']))
        return {'pairing_id': str(row['pairing_id']), 'pairing_code': code, 'profile': parts[0] + '_' + parts[1]}


@app.post('/v1/host/ea-pairing')
def host_ea_pairing(body: dict, request: Request,
                    x_destinedfx_host_token: str | None = Header(default=None)):
    if (request.client.host if request.client else '') not in ('127.0.0.1', '::1', 'localhost'):
        raise HTTPException(403, detail={'code': 'HOST_LOCAL_ONLY', 'message': 'Host provisioning is loopback only'})
    if not _host_token_ok(request, x_destinedfx_host_token):
        raise HTTPException(401, detail={'code': 'HOST_TOKEN_REQUIRED', 'message': 'A valid host token is required'})
    return _host_pairing_code(str(body.get('profile', '')), force=bool(body.get('force')))


@app.get('/v1/host/state')
def host_state(request: Request, profile: str = Query(default='FBS_LIVE'),
               x_destinedfx_host_token: str | None = Header(default=None)):
    if (request.client.host if request.client else '') not in ('127.0.0.1', '::1', 'localhost'):
        raise HTTPException(403, detail={'code': 'HOST_LOCAL_ONLY', 'message': 'Host state is loopback only'})
    if not _host_token_ok(request, x_destinedfx_host_token):
        raise HTTPException(401, detail={'code': 'HOST_TOKEN_REQUIRED', 'message': 'A valid host token is required'})
    parts = _host_profile_parts(profile)
    if parts is None:
        raise HTTPException(422, detail={'code': 'PROFILE_INVALID', 'message': 'A supported broker and mode are required'})
    file_state = _file_state_for_profile(parts[0] + '_' + parts[1])
    if file_state is not None:
        return file_state
    with tx() as c:
        row = c.execute(
            """SELECT p.heartbeat, p.heartbeat_seq, m.broker_brand, m.account_mode
               FROM auto_pairings a JOIN pairings p ON p.id = a.pairing_id
               LEFT JOIN managed_accounts m ON m.pairing_id = p.id
               WHERE a.profile_key = ? ORDER BY a.updated DESC LIMIT 1""",
            (parts[0] + '_' + parts[1],),
        ).fetchone()
        if not row:
            row = c.execute(
                """SELECT p.heartbeat, p.heartbeat_seq, m.broker_brand, m.account_mode
                   FROM managed_accounts m JOIN pairings p ON p.id = m.pairing_id
                   WHERE m.broker_brand = ? AND m.account_mode = ? AND m.revoked = 0
                   ORDER BY p.created DESC LIMIT 1""",
                (parts[0], parts[1]),
            ).fetchone()
    if not row or not row['heartbeat']:
        return {'profile': profile, 'connected': False, 'ea_state': 'OFFLINE', 'error': 'No authenticated EA heartbeat yet'}
    try:
        beat = json.loads(row['heartbeat'])
    except (TypeError, ValueError):
        beat = None
    if not isinstance(beat, dict):
        return {'profile': profile, 'connected': False, 'ea_state': 'OFFLINE', 'error': 'Stored EA heartbeat is unreadable'}
    account = beat.get('account') if isinstance(beat.get('account'), dict) else {}
    config = beat.get('configuration') if isinstance(beat.get('configuration'), dict) else {}
    try:
        age = max(0, int(time.time() - datetime.fromisoformat(str(beat.get('timestamp')).replace('Z', '+00:00')).timestamp()))
    except (TypeError, ValueError):
        age = -1
    return {
        'profile': profile,
        'broker': parts[0],
        'connected': bool(beat.get('terminal_connected')),
        'ea_state': str(beat.get('state', 'UNKNOWN')),
        'trade_allowed': bool(beat.get('trade_allowed')),
        'heartbeat_age_seconds': age,
        'login': str(account.get('login', '')),
        'server': str(account.get('server', '')),
        'account_mode': str(account.get('account_mode', '')),
        'balance': account.get('balance'),
        'equity': account.get('equity'),
        'open_positions': len(beat.get('open_positions') or []),
        'scan_symbols': len(config.get('symbols') or []),
        'scan_only': bool(config.get('scan_only')),
        'last_error': str(beat.get('last_error', ''))[:240],
    }


@app.post('/v1/host/ea-command')
def host_ea_command(body: dict, request: Request,
                    x_destinedfx_host_token: str | None = Header(default=None)):
    """Queue one command for the file-bridge EA. Loopback and host token only."""
    if (request.client.host if request.client else '') not in ('127.0.0.1', '::1', 'localhost'):
        raise HTTPException(403, detail={'code': 'HOST_LOCAL_ONLY', 'message': 'Host commands are loopback only'})
    if not _host_token_ok(request, x_destinedfx_host_token):
        raise HTTPException(401, detail={'code': 'HOST_TOKEN_REQUIRED', 'message': 'A valid host token is required'})
    parts = _host_profile_parts(str(body.get('profile', '')))
    command = body.get('command')
    if parts is None or not isinstance(command, dict) or not command:
        raise HTTPException(422, detail={'code': 'COMMAND_INVALID', 'message': 'A supported profile and a command object are required'})
    check_json(command)
    # Host loopback route must not bypass the app order gates: opening and
    # destructive actions go through /v1/app/commands validation + LIVE
    # lease. Only state controls are accepted here.
    if str(command.get('action','')).upper() not in ('START','STOP','PAUSE','RESUME','EMERGENCY_STOP'):
        raise HTTPException(422, detail={'code': 'HOST_COMMAND_ACTION_BLOCKED',
            'message': 'Opening/close/tighten actions must use the gated app command route'})
    command.setdefault('issued_at', int(time.time()))
    command.setdefault('request_id', str(uuid.uuid4()))
    key = parts[0] + '_' + parts[1]
    profile = next((p for p in file_bridge.load_profiles(_FILE_BRIDGE_PROFILE_PATH) if p['profile'] == key), None)
    if not profile or not profile.get('command_path'):
        raise HTTPException(404, detail={'code': 'FILE_BRIDGE_PROFILE_NOT_FOUND', 'message': 'The active MT5 profile has no file-bridge command path'})
    file_bridge.write_command(profile['command_path'], command)
    return {'accepted': True, 'profile': key, 'command_path': profile['command_path']}


@app.post('/v1/app/host/mt5/start')
def app_start_mt5_host(body: dict, authorization: str | None = Header(default=None)):
    """Boot this host's MT5 terminal, auto-login the saved account, and attach the EA.

    The terminal is started by the repository's existing mt5_login.sh. No order
    is submitted here. The app sends START separately; the EA is scan-only when
    the account balance is zero.
    """
    p = auth(authorization, 'app')
    brand = str(body.get('broker', '')).strip().upper()
    mode = str(body.get('mode', '')).strip().upper()
    if brand not in ('FBS', 'EXNESS', 'ICMARKETS', 'HFM', 'DERIV', 'XS') or mode not in ('DEMO', 'LIVE'):
        raise HTTPException(422, detail={'code': 'PROFILE_INVALID', 'message': 'A supported broker and mode are required'})
    with tx() as c:
        managed = c.execute(
            'SELECT broker_brand,account_mode,login_enc,server_enc FROM managed_accounts WHERE pairing_id=? AND revoked=0',
            (p['id'],),
        ).fetchone()
    if not managed:
        raise HTTPException(409, detail={'code': 'MANAGED_ACCOUNT_REQUIRED', 'message': 'Connect this broker/mode in the app first'})
    if str(managed['broker_brand']).upper() != brand or str(managed['account_mode']).upper() != mode:
        raise HTTPException(409, detail={'code': 'PROFILE_MISMATCH', 'message': 'The saved account does not match the requested broker/mode'})
    root = str(Path(__file__).resolve().parent.parent)
    log_path = Path(os.getenv('DESTINEDFX_HOST_CONTROL_DIR', os.path.join(root, '.data', 'runtime'))).parent / 'logs' / 'app-start-mt5.log'
    log_path.parent.mkdir(parents=True, exist_ok=True)
    marker = Path(root) / '.data' / 'run' / 'app-start-mt5.pid'
    marker.parent.mkdir(parents=True, exist_ok=True)
    try:
        old = int(marker.read_text().strip())
        if old > 1 and Path(f'/proc/{old}').exists():
            return {'accepted': True, 'status': 'ALREADY_STARTING', 'pid': old, 'profile': brand + '_' + mode}
    except (OSError, ValueError):
        pass
    pairing = _host_pairing_code(brand + '_' + mode, p['id'])
    fernet, _ = managed_config()
    try:
        expected_login = fernet.decrypt(str(managed['login_enc']).encode('ascii')).decode('ascii')
        expected_server = fernet.decrypt(str(managed['server_enc']).encode('ascii')).decode('ascii')
    except Exception:
        raise HTTPException(409, detail={'code': 'MANAGED_CREDENTIALS_MISSING',
            'message': 'The saved account has no readable login; reconnect this broker/mode in the app'})
    env = os.environ.copy()
    env['MT5_EA_PAIRING_CODE'] = pairing['pairing_code']
    env['MT5_EA_EXPECTED_LOGIN'] = expected_login
    env['MT5_EA_EXPECTED_SERVER'] = expected_server
    env['MT5_EA_EXPECTED_MODE'] = mode
    env['MT5_SCAN_ONLY'] = '1' if mode == 'LIVE' else '0'
    env['MT5_RESTART'] = '1'
    env['MT5_BROKER'] = brand
    env['MT5_MODE'] = mode.lower()
    with log_path.open('ab') as log:
        proc = subprocess.Popen(
            ['bash', str(Path(root) / 'scripts' / 'lightning' / 'mt5_login.sh'), '--broker', brand, '--mode', mode],
            cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT, start_new_session=True,
        )
    marker.write_text(str(proc.pid))
    return {'accepted': True, 'status': 'STARTING', 'pid': proc.pid, 'profile': brand + '_' + mode}


@app.post('/host/shutdown-safe')
@app.post('/v1/app/host/shutdown-safe')
@app.post('/v1/app/host/prepare-stop')
def prepare_host_stop(authorization:str|None=Header(default=None),
                      x_management_identity:str|None=Header(default=None)):
    p=auth(authorization,'app')
    _require_pairing_owner(p,x_management_identity)
    if not LINUX_HOST_MODE or HOST_PROFILE != 'EPHEMERAL':
        raise HTTPException(409,detail={'code':'HOST_LIFECYCLE_UNAVAILABLE','message':'This Bridge is not running the owner-controlled Codespaces host lifecycle'})

    # Serialize shutdown preparation with the command insertion transactions.
    with tx(True) as c:
        c.execute(
            """INSERT INTO host_control(key,value,updated)
               VALUES('shutdown_prepared',?,?)
               ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated=excluded.updated""",
            (HOST_GENERATION,time.time()),
        )

    try:
        safety=inspect_shutdown_safety(DB_PATH,heartbeat_stale_seconds=STALE)
        if not safety['safe']:
            raise HTTPException(409,detail={'code':'HOST_STOP_BLOCKED','reasons':safety['reasons'],
                'message':'Stop the EA and resolve open positions, active orders, stale broker state or unfinished commands before stopping the host'})

        backup=backup_database(DB_PATH,Path(HOST_CONTROL_DIR).parent/'backups')
        backup_safety=inspect_shutdown_safety(backup,heartbeat_stale_seconds=STALE)
        current_safety=inspect_shutdown_safety(DB_PATH,heartbeat_stale_seconds=STALE)
        if not backup_safety['safe'] or not current_safety['safe']:
            reasons=sorted(set(backup_safety['reasons']) | set(current_safety['reasons']))
            raise HTTPException(409,detail={'code':'HOST_STOP_STATE_CHANGED','reasons':reasons,
                'message':'Broker state changed during backup verification; the host remains online and shutdown was cancelled'})
        if not run_stop_script_preflight():
            raise HTTPException(503,detail={'code':'HOST_STOP_PREFLIGHT_FAILED',
                'message':'The local stop.sh preflight did not acknowledge safe isolated-slot cleanup; the Codespace must remain running'})
    except HTTPException:
        try: cancel_stop(HOST_CONTROL_DIR,DB_PATH,HOST_GENERATION)
        except sqlite3.Error: pass
        raise
    except (OSError,sqlite3.Error):
        try: cancel_stop(HOST_CONTROL_DIR,DB_PATH,HOST_GENERATION)
        except sqlite3.Error: pass
        raise HTTPException(503,detail={'code':'HOST_BACKUP_FAILED',
            'message':'A verified database backup and safe-state recheck could not be completed; the host was not prepared for shutdown'})
    return {'status':'PREPARED','host_generation':HOST_GENERATION,'backup_verified':True,
            'stop_script_ack':True,'stop_script_status':'PREFLIGHT_PASSED',
            'backup_name':backup.name,'broker_safety':current_safety,'backup_safety':backup_safety}


@app.post('/v1/app/host/cancel-stop')
def cancel_host_stop(authorization:str|None=Header(default=None),
                     x_management_identity:str|None=Header(default=None)):
    p=auth(authorization,'app')
    _require_pairing_owner(p,x_management_identity)
    if not LINUX_HOST_MODE or HOST_PROFILE != 'EPHEMERAL':
        raise HTTPException(409,detail={'code':'HOST_LIFECYCLE_UNAVAILABLE','message':'This Bridge is not running the owner-controlled Codespaces host lifecycle'})
    try: cancel_stop(HOST_CONTROL_DIR,DB_PATH,HOST_GENERATION)
    except sqlite3.Error:
        raise HTTPException(503,detail={'code':'HOST_STOP_CANCEL_FAILED','message':'The durable host-shutdown gate could not be cleared'})
    return {'status':'CANCELLED','host_generation':HOST_GENERATION}


@app.post('/v1/app/analysis',response_model=AnalysisResponse)
def app_analysis(x:AnalysisRequest,authorization:str|None=Header(default=None)):
    """Run deterministic analysis on an authenticated server-fetched snapshot.

    This endpoint is deliberately analysis-only: the response is always marked
    non-executable by the quantitative module and is never translated into a
    broker command. Reusing a request ID returns the original response; changing
    its payload is rejected to prevent accidental duplicate work.
    """
    p=auth(authorization,'app')
    identity_payload=x.model_dump(mode='json')
    identity_raw=json.dumps(identity_payload,sort_keys=True,separators=(',',':'),allow_nan=False)
    payload_hash=digest(identity_raw)
    with tx() as c:
        prior=c.execute('SELECT payload_hash,response FROM analysis_requests WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
    if prior:
        if not hmac.compare_digest(prior['payload_hash'],payload_hash):
            raise HTTPException(409,'request_id was already used for a different analysis payload')
        return json.loads(prior['response'])
    symbol=analysis_policy_symbol(x.symbol); timeframe=x.timeframe.strip().upper()
    if not symbol:
        raise HTTPException(422,'Unsupported symbol')
    if timeframe not in ANALYSIS_TIMEFRAME_POLICY:
        raise HTTPException(422,'Unsupported timeframe; expected one of M1, M5, M15, M30, H1, H4, D1, W1')
    provider=fetch_mt5_terminal_snapshot(symbol,timeframe,authorization)
    server_now_ms,timeframe,interval_ms,max_age_ms,allow_session_gaps=validate_analysis_snapshot(x,provider)
    quote=provider['quote']
    payload={
        'symbol':symbol,'timeframe':timeframe,'strategy_id':x.strategy_id,
        'source':provider['provider_id'],'now_ms':server_now_ms,
        'provider_retrieved_at_ms':provider['observed_ms'],
        'expected_interval_ms':interval_ms,'max_candle_age_ms':max_age_ms,
        'asset_class':provider['asset_class'],'allow_session_gaps':allow_session_gaps,
        'quote_bid':quote.bid,'quote_ask':quote.ask,
        'candles':[c.model_dump(mode='json') for c in provider['candles']],
    }
    raw=json.dumps(payload,sort_keys=True,separators=(',',':'),allow_nan=False)
    response=json.loads(analyze_json(raw))
    # The quantitative contract is the final safety boundary for this route.
    response.update({
        'provider_retrieved_at_ms':provider['observed_ms'],
        'quote_bid':quote.bid,
        'quote_ask':quote.ask,
        'quote_retrieved_at_ms':quote.timestamp_ms,
        'quote_source':provider['provider_id'],
        'server_now_ms':server_now_ms,
        'executable':False,
    })
    validated=AnalysisResponse.model_validate(response)
    serialized=json.dumps(validated.model_dump(mode='json'),sort_keys=True,separators=(',',':'),allow_nan=False)
    with tx(True) as c:
        try:
            c.execute('INSERT INTO analysis_requests(pairing_id,request_id,payload_hash,response,created) VALUES(?,?,?,?,?)',(p['id'],x.request_id,payload_hash,serialized,time.time()))
        except sqlite3.IntegrityError:
            prior=c.execute('SELECT payload_hash,response FROM analysis_requests WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
            if not prior or not hmac.compare_digest(prior['payload_hash'],payload_hash):
                raise HTTPException(409,'request_id was already used for a different analysis payload')
            serialized=prior['response']
        if validated.state=='CANDIDATE' and notifications is not None:
            dedupe=f"analysis:{p['id']}:{symbol}:{timeframe}:{validated.direction}:{validated.candle_timestamp_ms}"
            notifications.enqueue(c,p['id'],'analysis.signal',{
                'symbol':symbol,'timeframe':timeframe,'direction':validated.direction,
                'entry':validated.entry,'stop_loss':validated.stop_loss,
                'take_profit':validated.take_profit,'reward_to_risk':validated.reward_to_risk,
                'confidence':validated.confidence_score,'status':validated.state,
            },dedupe)
    return json.loads(serialized)

@app.get('/v1/terminal/news-verdict')
def terminal_news_verdict(symbol:str=Query(min_length=1,max_length=64),authorization:str|None=Header(default=None)):
    auth(authorization,'terminal')
    verdict=provider_news(symbol.strip().upper())
    ok,detail=validate_news_verdict(verdict,symbol.strip().upper())
    if not ok and verdict.get('status')=='CLEAR': verdict['status']='UNKNOWN'
    verdict['detail']=detail; verdict['blackout_before_seconds']=NEWS_BEFORE; verdict['blackout_after_seconds']=NEWS_AFTER
    return verdict

@app.get('/v1/app/trades')
def app_trades(limit:int=Query(default=50,ge=1,le=200),cursor:int=Query(default=0,ge=0),updated_after:float=Query(default=0,ge=0),authorization:str|None=Header(default=None)):
    p=auth(authorization,'app'); watermark=time.time()
    with tx(True) as c:
        # Backfill current ledger rows after upgrading from the pre-event-feed schema.
        missing=c.execute('SELECT l.identity FROM trade_ledger l LEFT JOIN trade_ledger_events e ON e.pairing_id=l.pairing_id AND e.identity=l.identity WHERE l.pairing_id=? AND e.id IS NULL',(p['id'],)).fetchall()
        for item in missing: _append_trade_ledger_event(c,p['id'],item['identity'])
        rows=c.execute('SELECT * FROM trade_ledger_events WHERE pairing_id=? AND id>? ORDER BY id LIMIT ?', (p['id'],cursor,limit)).fetchall()
    next_cursor=max([cursor]+[r['id'] for r in rows])
    return {'cursor':next_cursor,'watermark':watermark,'trades':[{'id':r['id'],'identity':r['identity'],'account_mode':r['account_mode'],'position_id':r['position_id'],'order_ticket':r['order_ticket'],'deal_ticket':r['deal_ticket'],'symbol':r['symbol'],'direction':r['direction'],'status':r['status'],'payload':json.loads(r['payload']),'updated_at':iso(datetime.fromtimestamp(r['created'],timezone.utc))} for r in rows]}

@app.post('/v1/app/demo-acceptance')
def accept_demo(x:DemoAcceptanceRequest,authorization:str|None=Header(default=None),
                x_management_identity:str|None=Header(default=None)):
    require_durable_execution()
    p=auth(authorization,'app')
    if not x_management_identity:
        raise HTTPException(401,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED','message':'Re-authenticate before accepting this DEMO profile'})
    identity=_management_identity_claims(x_management_identity)
    if (not p['owner_subject'] or not p['owner_tenant'] or
        identity['sub']!=p['owner_subject'] or identity['tenant_id']!=p['owner_tenant']):
        raise HTTPException(403,detail={'code':'MANAGEMENT_IDENTITY_MISMATCH','message':'The current management user does not own this DEMO pairing'})
    if not x.confirm_demo:
        raise HTTPException(422,'Explicit DEMO acceptance is required')
    managed,job,worker,beat=_current_ready_context(p,'DEMO')
    if managed['access_type']!='MASTER' or not heartbeat_news_clear(beat):
        raise HTTPException(409,'DEMO acceptance requires a MASTER account and fresh clear evidence')
    if not managed['credential_generation']:
        raise HTTPException(409,detail={'code':'CREDENTIAL_GENERATION_REQUIRED','message':'The DEMO credential generation must be recorded before acceptance'})
    try:
        evidence=DemoPassEvidence.model_validate_json(x.evidence_document)
    except Exception as exc:
        raise HTTPException(422,detail={'code':'DEMO_PASS_EVIDENCE_INVALID','message':'The submitted DEMO PASS document is malformed or incomplete'}) from exc
    try:
        accepted_days=[datetime.strptime(day,'%Y-%m-%d').date() for day in evidence.accepted_days]
    except ValueError as exc:
        raise HTTPException(422,detail={'code':'DEMO_PASS_EVIDENCE_INVALID','message':'Accepted DEMO soak days must use YYYY-MM-DD dates'}) from exc
    today=now().astimezone(timezone.utc).date()
    expected_account_digest=demo_soak_account_digest(beat['account'])
    with tx() as c:
        soak_rows_desc=c.execute('''SELECT * FROM demo_soak_daily WHERE pairing_id=? AND invalid=0
                                   AND account_digest=? AND credential_generation=? AND worker_id=?
                                   AND worker_generation=? AND host_generation=?
                                   ORDER BY day_utc DESC LIMIT 7''',
                                 (p['id'],expected_account_digest,managed['credential_generation'],
                                  job['worker_id'],worker['generation'],HOST_GENERATION)).fetchall()
        closed_rows=c.execute('''SELECT identity,position_id,deal_ticket,payload FROM trade_ledger
                                 WHERE pairing_id=? AND account_mode='DEMO' AND status='CLOSED'
                                 AND position_id IS NOT NULL AND deal_ticket IS NOT NULL''',(p['id'],)).fetchall()
    selected_rows=list(reversed(soak_rows_desc[:evidence.soak_days]))
    recorded_days=[row['day_utc'] for row in selected_rows]
    try:
        recorded_dates=[datetime.strptime(day,'%Y-%m-%d').date() for day in recorded_days]
    except ValueError:
        recorded_dates=[]
    accepted_days_are_valid=(
        len(selected_rows)==evidence.soak_days and len(accepted_days)>=5 and
        accepted_days==sorted(set(accepted_days)) and accepted_days==recorded_dates and
        all((accepted_days[index]-accepted_days[index-1]).days==1 for index in range(1,len(accepted_days))) and
        accepted_days[-1] <= today and (today-accepted_days[-1]).days <= 1
    )
    daily_soak_quality=True
    observed_instance_ids=set()
    for row in selected_rows:
        try:
            instance_ids=json.loads(row['ea_instance_ids'])
            day=datetime.strptime(row['day_utc'],'%Y-%m-%d').date()
            first=datetime.fromtimestamp(row['first_seen'],timezone.utc).date()
            last=datetime.fromtimestamp(row['last_seen'],timezone.utc).date()
        except Exception:
            daily_soak_quality=False
            continue
        if (not isinstance(instance_ids,list) or not instance_ids or
            row['heartbeat_count']<12 or row['risk_clear_count']<1 or
            row['news_clear_count']<1 or row['reconciliation_count']<1 or
            row['last_seen']-row['first_seen']<60 or
            first!=day or last!=day or row['last_seen']>time.time()+5):
            daily_soak_quality=False
        else:
            observed_instance_ids.update(value for value in instance_ids if isinstance(value,str) and value)
    restart_instances_observed=len(observed_instance_ids)
    closed_trade_count_observed=len(closed_rows)
    closed_trade_rows_valid=True
    for row in closed_rows:
        try:
            trade=json.loads(row['payload'])
        except Exception:
            closed_trade_rows_valid=False
            continue
        if (not isinstance(trade,dict) or trade.get('kind')!='closed_position' or
            trade.get('lifecycle')!='CLOSED' or not isinstance(trade.get('deals'),list) or
            not trade['deals'] or not row['identity'] or not row['position_id'] or not row['deal_ticket']):
            closed_trade_rows_valid=False
    evidence_paths_valid=(
        len(set(evidence.evidence_paths))==len(evidence.evidence_paths) and
        all(item.strip() and len(item)<=512 and not item.startswith('/') and chr(92) not in item and
            not any(part in ('','.','..') for part in item.split('/')) and
            not any(ord(ch)<32 or ord(ch)==127 for ch in item) for item in evidence.evidence_paths)
    )
    if any((
        evidence.evidence_version != 1,
        evidence.pairing_id != p['id'],
        evidence.broker.strip().upper() != managed['broker_brand'],
        evidence.mode.strip().upper() != 'DEMO',
        evidence.status.strip().upper() != 'PASS',
        evidence.account_login != beat['account'].get('login'),
        evidence.server != beat['account'].get('server'),
        evidence.credential_generation != managed['credential_generation'],
        evidence.worker_id != job['worker_id'],
        evidence.worker_generation != worker['generation'],
        evidence.host_generation != HOST_GENERATION,
        evidence.soak_days not in range(5,8),
        not accepted_days_are_valid,
        not daily_soak_quality,
        evidence.restart_instances != restart_instances_observed or restart_instances_observed<2,
        evidence.closed_trade_count != closed_trade_count_observed or closed_trade_count_observed<1,
        not closed_trade_rows_valid,
        evidence.order_lifecycle_pass is not True or closed_trade_count_observed<1,
        evidence.daily_reconciliation_pass is not True or not selected_rows or any(row['reconciliation_count']<1 for row in selected_rows),
        evidence.restart_test_pass is not True or restart_instances_observed<2,
        evidence.risk_controls_pass is not True or not selected_rows or any(row['risk_clear_count']<1 for row in selected_rows),
        not selected_rows or any(row['news_clear_count']<1 for row in selected_rows),
        not evidence_paths_valid,
        evidence.bridge_proof != demo_pass_bridge_proof(evidence),
    )):
        raise HTTPException(409,detail={'code':'DEMO_PASS_EVIDENCE_MISMATCH','message':'The DEMO PASS must match five-to-seven server-recorded soak days, risk/news/reconciliation telemetry, two EA instances, a reconciled closed trade, and the current pairing/worker/host identity'})
    # Hash the exact UTF-8 JSON document received by the Bridge; never trust a client-supplied digest.
    pass_evidence_digest=hashlib.sha256(x.evidence_document.encode('utf-8')).hexdigest()
    account=beat['account']
    raw=json.dumps({'pairing_id':p['id'],'broker_brand':managed['broker_brand'],'account':account,
                    'credential_generation':managed['credential_generation'],
                    'pass_evidence_digest':pass_evidence_digest,
                    'heartbeat_seq':p['heartbeat_seq'],'worker_id':job['worker_id'],
                    'worker_generation':worker['generation'],'host_generation':HOST_GENERATION},
                   sort_keys=True,separators=(',',':'))
    acceptance_id=str(uuid.uuid4()); now_epoch=time.time(); expires=now_epoch+86400
    with tx(True) as c:
        # Update/reacceptance revokes all dependent LIVE leases and challenges first.
        c.execute("""UPDATE pairings SET live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL
                     WHERE id IN (SELECT pairing_id FROM live_profile_links WHERE demo_pairing_id=?)""",(p['id'],))
        c.execute('UPDATE live_profile_links SET revoked=1 WHERE demo_pairing_id=?',(p['id'],))
        c.execute('UPDATE live_challenges SET used=1 WHERE demo_pairing_id=? AND used=0',(p['id'],))
        previous=c.execute('SELECT id FROM demo_acceptances WHERE pairing_id=?',(p['id'],)).fetchone()
        if previous:
            acceptance_id=previous['id']
            c.execute('''UPDATE demo_acceptances SET broker_brand=?,login=?,server=?,company=?,currency=?,
                         account_mode='DEMO',heartbeat_seq=?,evidence_digest=?,accepted_at=?,expires_at=?,
                         credential_generation=?,worker_id=?,worker_generation=?,host_generation=?,
                         pass_evidence_digest=?,revoked=0 WHERE id=? AND pairing_id=?''',
                (managed['broker_brand'],account['login'],account['server'],account['company'],
                 account['currency'],p['heartbeat_seq'],digest(raw),now_epoch,expires,
                 managed['credential_generation'],job['worker_id'],worker['generation'],
                 HOST_GENERATION,pass_evidence_digest,acceptance_id,p['id']))
        else:
            c.execute('''INSERT INTO demo_acceptances
                (id,pairing_id,broker_brand,login,server,company,currency,account_mode,heartbeat_seq,
                 evidence_digest,accepted_at,expires_at,credential_generation,worker_id,worker_generation,
                 host_generation,pass_evidence_digest,revoked)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)''',
                (acceptance_id,p['id'],managed['broker_brand'],account['login'],account['server'],
                 account['company'],account['currency'],'DEMO',p['heartbeat_seq'],digest(raw),
                 now_epoch,expires,managed['credential_generation'],job['worker_id'],worker['generation'],
                 HOST_GENERATION,pass_evidence_digest))
    return {'accepted':True,'acceptance_id':acceptance_id,'pairing_id':p['id'],
            'broker_brand':managed['broker_brand'],'login':account['login'],'server':account['server'],
            'credential_generation':managed['credential_generation'],'evidence_digest':pass_evidence_digest,
            'expires_at':iso(datetime.fromtimestamp(expires,timezone.utc))}

@app.post('/v1/app/live-profile-association')
def associate_live_profile(x:LiveProfileAssociationRequest, authorization:str|None=Header(default=None),
                            x_management_identity:str|None=Header(default=None)):
    require_durable_execution()
    p=auth(authorization,'app')
    if not x_management_identity:
        raise HTTPException(401,detail={'code':'MANAGEMENT_IDENTITY_REQUIRED','message':'Re-authenticate before linking DEMO and LIVE profiles'})
    identity=_management_identity_claims(x_management_identity)
    if (not p['owner_subject'] or not p['owner_tenant'] or
        identity['sub']!=p['owner_subject'] or identity['tenant_id']!=p['owner_tenant']):
        raise HTTPException(403,detail={'code':'MANAGEMENT_IDENTITY_MISMATCH','message':'The current management user does not own this LIVE pairing'})
    if not x.confirm_association:
        raise HTTPException(422,'Explicit DEMO-to-LIVE association is required')
    managed,job,worker,beat=_current_ready_context(p,'LIVE')
    live_account=beat.get('account') or {}
    if managed['access_type']!='MASTER' or not managed['credential_generation']:
        raise HTTPException(409,detail={'code':'LIVE_PROFILE_NOT_ELIGIBLE','message':'A verified MASTER LIVE profile with a credential generation is required'})
    link={
        'pairing_id':p['id'],'demo_pairing_id':x.demo_pairing_id,
        'demo_acceptance_id':x.demo_acceptance_id,'broker_brand':managed['broker_brand'],
        'login':live_account.get('login'),'server':live_account.get('server'),
        'credential_generation':managed['credential_generation'],'revoked':0,
    }
    acceptance,demo_managed,demo_pair=_verified_live_demo_association(p,link,managed,beat)
    associated_at=time.time()
    with tx(True) as c:
        # Re-linking a LIVE profile revokes its earlier lease/challenges before replacing the association.
        c.execute('UPDATE pairings SET live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL WHERE id=?',(p['id'],))
        c.execute('UPDATE live_challenges SET used=1 WHERE pairing_id=? AND used=0',(p['id'],))
        c.execute('''INSERT INTO live_profile_links
            (pairing_id,demo_acceptance_id,demo_pairing_id,broker_brand,login,server,credential_generation,created_at,revoked)
            VALUES(?,?,?,?,?,?,?,?,0)
            ON CONFLICT(pairing_id) DO UPDATE SET demo_acceptance_id=excluded.demo_acceptance_id,
              demo_pairing_id=excluded.demo_pairing_id,broker_brand=excluded.broker_brand,
              login=excluded.login,server=excluded.server,credential_generation=excluded.credential_generation,
              created_at=excluded.created_at,revoked=0''',
            (p['id'],x.demo_acceptance_id,x.demo_pairing_id,managed['broker_brand'],
             live_account['login'],live_account['server'],managed['credential_generation'],associated_at))
        pair_check=c.execute('SELECT owner_subject,owner_tenant FROM pairings WHERE id=?',(x.demo_pairing_id,)).fetchone()
        acceptance_check=c.execute('''SELECT credential_generation,worker_id,worker_generation,host_generation,
                                      pass_evidence_digest,revoked,expires_at
                                      FROM demo_acceptances WHERE id=? AND pairing_id=?''',
                                   (x.demo_acceptance_id,x.demo_pairing_id)).fetchone()
        live_check=c.execute('SELECT credential_generation FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
        demo_check=c.execute('SELECT credential_generation FROM managed_accounts WHERE pairing_id=?',(x.demo_pairing_id,)).fetchone()
        job_check=c.execute("SELECT worker_id,status FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1",
                             (x.demo_pairing_id,)).fetchone()
        worker_check=c.execute("SELECT generation,status,expires_at FROM worker_identities WHERE worker_id=?",
                               (job_check['worker_id'],)).fetchone() if job_check and job_check['worker_id'] else None
        if (not pair_check or pair_check['owner_subject']!=p['owner_subject'] or pair_check['owner_tenant']!=p['owner_tenant'] or
            not acceptance_check or acceptance_check['revoked'] or acceptance_check['expires_at']<=associated_at or
            not re.fullmatch(r'[0-9a-fA-F]{64}',acceptance_check['pass_evidence_digest'] or '') or
            not live_check or live_check['credential_generation']!=managed['credential_generation'] or
            not demo_check or demo_check['credential_generation']!=acceptance_check['credential_generation'] or
            not job_check or job_check['status']!='READY' or job_check['worker_id']!=acceptance_check['worker_id'] or
            not worker_check or worker_check['status']!='ACTIVE' or worker_check['expires_at']<=associated_at or
            worker_check['generation']!=acceptance_check['worker_generation'] or
            acceptance_check['host_generation']!=HOST_GENERATION):
            raise HTTPException(409,detail={'code':'PROFILE_ASSOCIATION_CHANGED','message':'Profile ownership, PASS evidence, worker or credentials changed during association'})
    return {'associated':True,'demo_pairing_id':x.demo_pairing_id,'demo_acceptance_id':x.demo_acceptance_id,
            'live_pairing_id':p['id'],'broker_brand':managed['broker_brand'],
            'demo_login':acceptance['login'],'demo_server':acceptance['server'],
            'demo_credential_generation':acceptance['credential_generation'],
            'live_login':live_account['login'],'live_server':live_account['server'],
            'live_credential_generation':managed['credential_generation'],
            'evidence_digest':acceptance['pass_evidence_digest'],
            'expires_at':iso(datetime.fromtimestamp(acceptance['expires_at'],timezone.utc)),
            'associated_at':iso(datetime.fromtimestamp(associated_at,timezone.utc))}

@app.get('/v1/app/demo-acceptance')
def demo_acceptance(authorization:str|None=Header(default=None)):
    p=auth(authorization,'app')
    with tx() as c:
        row=c.execute('''SELECT id,broker_brand,login,server,company,currency,account_mode,credential_generation,
                         pass_evidence_digest,accepted_at,expires_at,revoked
                         FROM demo_acceptances WHERE pairing_id=? ORDER BY accepted_at DESC LIMIT 1''',(p['id'],)).fetchone()
    if not row or row['revoked'] or row['expires_at']<=time.time():
        return {'accepted':False}
    return {'accepted':True,'pairing_id':p['id'],**dict(row)}

@app.delete('/v1/app/demo-acceptance')
def revoke_demo_acceptance(authorization:str|None=Header(default=None)):
    p=auth(authorization,'app')
    with tx(True) as c:
        c.execute("""UPDATE pairings SET live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL
                     WHERE id IN (SELECT pairing_id FROM live_profile_links WHERE demo_pairing_id=?)""",(p['id'],))
        c.execute('UPDATE live_profile_links SET revoked=1 WHERE demo_pairing_id=?',(p['id'],))
        c.execute('UPDATE live_challenges SET used=1 WHERE demo_pairing_id=? AND used=0',(p['id'],))
        c.execute('UPDATE demo_acceptances SET revoked=1 WHERE pairing_id=?',(p['id'],))
    return {'revoked':True}

@app.post('/v1/app/live-challenge')
def create_live_challenge(authorization:str|None=Header(default=None)):
    require_durable_execution()
    require_live_host_isolation(minimum_active_slots=1)
    p=auth(authorization,'app')
    managed,job,worker,beat=_current_ready_context(p,'LIVE')
    if managed['account_mode']!='LIVE' or managed['access_type']!='MASTER':
        raise HTTPException(409,detail={'code':'REAL_MT5_SESSION_REQUIRED','message':'Log in to the exact REAL MT5 account with TRADE access first'})
    account=beat.get('account') or {}
    challenge_id=secrets.token_urlsafe(24); now_epoch=time.time(); expires=now_epoch+120
    with tx(True) as c:
        c.execute('UPDATE live_session_challenges SET used=1 WHERE pairing_id=? AND used=0',(p['id'],))
        c.execute('''INSERT INTO live_session_challenges
            (id,pairing_id,challenge_hash,broker_brand,login,server,company,worker_id,worker_generation,
             host_generation,credential_generation,expires_at,used,created_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?, ?,0,?)''',
            (challenge_id,p['id'],digest(challenge_id),managed['broker_brand'],account['login'],
             account['server'],account['company'],job['worker_id'],worker['generation'],
             HOST_GENERATION,managed['credential_generation'] or '',expires,now_epoch))
    return {
        'pairing_id':p['id'],
        'challenge_id':challenge_id,
        'expires_at':iso(datetime.fromtimestamp(expires,timezone.utc)),
        'typed_confirmation':'CONFIRM REAL TRADE',
        'broker_brand':managed['broker_brand'],
        'login':account['login'],
        'server':account['server'],
        'account_mode':'LIVE',
        'credential_generation':managed['credential_generation'] or '',
    }

@app.post('/v1/app/live-authorization')
def authorize_live(x:LiveAuthorization,authorization:str|None=Header(default=None)):
    require_durable_execution()
    require_live_host_isolation(minimum_active_slots=1)
    p=auth(authorization,'app')
    now_epoch=time.time()
    with tx(True) as c:
        challenge=c.execute('SELECT * FROM live_session_challenges WHERE id=? AND challenge_hash=? AND pairing_id=?',
                            (x.challenge_id,digest(x.challenge_id),p['id'])).fetchone()
    if not challenge or challenge['used'] or challenge['expires_at']<=now_epoch:
        raise HTTPException(409,detail={'code':'LIVE_CHALLENGE_INVALID','message':'The LIVE confirmation is expired or already used'})
    if x.typed_confirmation != 'CONFIRM REAL TRADE':
        raise HTTPException(422,detail={'code':'REAL_TRADE_CONFIRMATION_REQUIRED','message':'Press CONFIRM REAL TRADE for this account'})
    managed,job,worker,beat=_current_ready_context(p,'LIVE')
    if managed['account_mode']!='LIVE' or managed['access_type']!='MASTER':
        raise HTTPException(409,detail={'code':'REAL_MT5_SESSION_REQUIRED','message':'The active terminal is not a REAL MASTER MT5 session'})
    account=beat.get('account') or {}
    if any((
        managed['broker_brand'] != challenge['broker_brand'],
        managed['credential_generation'] != challenge['credential_generation'],
        job['worker_id'] != challenge['worker_id'],
        worker['generation'] != challenge['worker_generation'],
        HOST_GENERATION != challenge['host_generation'],
        account.get('login') != challenge['login'],
        account.get('server') != challenge['server'],
        account.get('company') != challenge['company'],
        account.get('account_mode') != 'LIVE',
    )):
        with tx(True) as c:
            c.execute('UPDATE live_session_challenges SET used=1 WHERE id=? AND used=0',(challenge['id'],))
        raise HTTPException(409,detail={'code':'LIVE_CONTEXT_CHANGED','message':'The authenticated REAL MT5 session changed; log in and confirm again'})
    with tx(True) as c:
        changed=c.execute('UPDATE live_session_challenges SET used=1 WHERE id=? AND used=0 AND expires_at>?',
                          (x.challenge_id,now_epoch))
        if changed.rowcount!=1:
            raise HTTPException(409,detail={'code':'LIVE_CHALLENGE_REPLAY','message':'REAL trade confirmation was already consumed'})
        until=253402300799.0
        c.execute('UPDATE pairings SET live_authorized_until=?,live_authorized_login=?,live_authorized_server=? WHERE id=?',
                  (until,account['login'],account['server'],p['id']))
    return {'authorized':True,'expires_at':iso(datetime.fromtimestamp(until,timezone.utc)),'duration_seconds':None}
@app.delete('/v1/app/live-authorization')
def revoke_live_authorization(authorization:str|None=Header(default=None)):
    p=auth(authorization,'app')
    with tx(True) as c:
        c.execute('UPDATE pairings SET live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL WHERE id=?',(p['id'],))
        c.execute('UPDATE live_challenges SET used=1 WHERE pairing_id=? AND used=0',(p['id'],))
        c.execute('UPDATE live_session_challenges SET used=1 WHERE pairing_id=? AND used=0',(p['id'],))
    return {'revoked':True}

@app.post('/v1/app/close-all-confirmation')
def close_all_confirmation(x:CloseAllConfirmation,authorization:str|None=Header(default=None)):
    require_durable_execution()
    p=auth(authorization,'app')
    if x.confirm_close_all is not True: raise HTTPException(422,'Explicit close-all confirmation is required')
    m,beat=destructive_context(p)
    account=beat['account']; raw=token(); expiry=time.time()+60
    with tx(True) as c:
        c.execute('INSERT INTO close_all_confirmations(token_hash,pairing_id,account_mode,login,server,expires_at,used) VALUES(?,?,?,?,?,?,0)',
                  (digest(raw),p['id'],m['account_mode'],account['login'],account['server'],expiry))
    return {'token':raw,'expires_at':iso(datetime.fromtimestamp(expiry,timezone.utc)),'duration_seconds':60}

def issue_destructive_command(x,p):
    try: raw_config=json.dumps(x.config,sort_keys=True,separators=(',',':'),allow_nan=False)
    except (TypeError,ValueError): raise HTTPException(422,'Invalid command config')
    with tx() as c:
        prior=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
    if prior:
        if prior['action']!=x.action or prior['request_config']!=raw_config:
            raise HTTPException(409,'request_id was already used for a different command payload')
        return {'id':prior['id'],'request_id':prior['request_id'],'action':prior['action'],'config':json.loads(prior['config']),'status':'acknowledged' if prior['ack'] else 'queued'}
    managed,beat=destructive_context(p)
    cfg=x.config
    targets=[]
    confirmation=None
    if x.action=='CANCEL_PENDING_SELECTED':
        supplied=cfg.get('tickets')
        if not isinstance(supplied,list) or len(supplied)!=1: raise HTTPException(422,'Exactly one selected order ticket is required')
        ticket=canonical_ticket(supplied[0])
        matches=[o for o in beat.get('active_orders',[]) if isinstance(o,dict) and snapshot_ticket(o.get('ticket'))==ticket]
        if len(matches)!=1: raise HTTPException(409,'Selected order ticket is missing or ambiguous in the fresh authenticated snapshot')
        found=matches[0]
        targets=[(ticket,ticket,'ORDER',float(found['remaining_volume']))]
    elif x.action=='CLOSE_POSITION_SELECTED':
        supplied=cfg.get('tickets')
        if not isinstance(supplied,list) or len(supplied)!=1: raise HTTPException(422,'Exactly one selected position ID is required')
        ticket=canonical_ticket(supplied[0])
        matches=[v for v in beat.get('open_positions',[]) if isinstance(v,dict) and snapshot_ticket(v.get('position_id'))==ticket]
        if len(matches)!=1: raise HTTPException(409,'Selected position ID is missing or ambiguous in the fresh authenticated snapshot')
        found=matches[0]
        target_id=snapshot_ticket(found.get('position_id')) if found else None
        if not found or not target_id: raise HTTPException(409,'Selected position ID is not in the fresh authenticated snapshot')
        targets=[(ticket,target_id,'POSITION',float(found['volume']))]
    elif x.action=='CANCEL_EA_PENDING':
        snapshot=beat.get('active_orders')
        if not isinstance(snapshot,list) or not snapshot or any(not isinstance(o,dict) or not isinstance(o.get('managed_by_ea'),bool) for o in snapshot):
            raise HTTPException(409,'EA order ownership is unknown or unmarked in the fresh snapshot')
        for order in snapshot:
            if isinstance(order,dict) and order.get('managed_by_ea') is True:
                ticket=snapshot_ticket(order.get('ticket'))
                if not ticket: raise HTTPException(409,'EA-managed active order has an invalid ticket in the fresh snapshot')
                targets.append((ticket,ticket,'ORDER',float(order['remaining_volume'])))
        if not targets: raise HTTPException(409,'Fresh snapshot contains no EA-managed pending orders')
    elif x.action=='CLOSE_ALL':
        raw_token=cfg.get('confirmation')
        if not isinstance(raw_token,str) or not raw_token: raise HTTPException(422,'A close-all confirmation token is required')
        actual=beat['account']
        if (cfg.get('account_login')!=actual.get('login') or cfg.get('account_server')!=actual.get('server')
            or cfg.get('account_mode')!=managed['account_mode']):
            raise HTTPException(409,'Close-all account metadata does not match the fresh authenticated account')
        for pos in beat.get('open_positions',[]):
            ticket=snapshot_ticket(pos.get('position_id')) if isinstance(pos,dict) else None
            position_id=snapshot_ticket(pos.get('position_id')) if isinstance(pos,dict) else None
            if not ticket or not position_id: raise HTTPException(409,'Open position snapshot contains an invalid ticket')
            targets.append((ticket,position_id,'POSITION',float(pos['volume'])))
        if not targets: raise HTTPException(409,'Close-all requires at least one open position in the fresh snapshot')
        if len({item[0] for item in targets})!=len(targets): raise HTTPException(409,'Open position snapshot contains duplicate tickets')
        supplied=cfg.get('tickets')
        if not isinstance(supplied,list) or any(not isinstance(t,str) for t in supplied): raise HTTPException(422,'Close-all tickets must list the fresh open position IDs')
        supplied=[canonical_ticket(t) for t in supplied]
        if len(supplied)!=len(set(supplied)) or set(supplied)!={item[0] for item in targets}: raise HTTPException(409,'Close-all tickets do not exactly match fresh open position IDs')
        confirmation=(digest(raw_token),managed['account_mode'],actual['login'],actual['server'])
    if len({item[0] for item in targets})!=len(targets): raise HTTPException(409,'Fresh snapshot contains duplicate target tickets')
    expiry=time.time()+30
    config={'tickets':[item[0] for item in targets],'expires_at':iso(datetime.fromtimestamp(expiry,timezone.utc)),
            'account_id':beat['account']['login'],'account_login':beat['account']['login'],
            'account_server':beat['account']['server'],'account_mode':managed['account_mode']}
    if confirmation: config['confirmation']=cfg['confirmation']
    serialized=json.dumps(config,separators=(',',':'),allow_nan=False)
    with tx(True) as c:
        _require_host_accepting_commands(c)
        pending_orders=c.execute("SELECT ack FROM commands WHERE pairing_id=? AND action='PLACE_MARKET_ORDER' AND expires_at>?",(p['id'],time.time())).fetchall()
        for pending in pending_orders:
            try: pending_outcome=json.loads(pending['ack']).get('outcome') if pending['ack'] else None
            except Exception: pending_outcome=None
            if pending_outcome!='REJECTED':
                raise HTTPException(409,detail={'code':'MARKET_ORDER_ALREADY_PENDING','message':'A recent market-order request is still awaiting broker/heartbeat reconciliation; do not submit another'})
        concurrent=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
        if concurrent:
            if concurrent['action']!=x.action or concurrent['request_config']!=raw_config: raise HTTPException(409,'request_id was already used for a different command payload')
            return {'id':concurrent['id'],'request_id':concurrent['request_id'],'action':concurrent['action'],'config':json.loads(concurrent['config']),'status':'acknowledged' if concurrent['ack'] else 'queued'}
        if confirmation:
            row=c.execute('SELECT * FROM close_all_confirmations WHERE token_hash=? AND pairing_id=?',(confirmation[0],p['id'])).fetchone()
            if (not row or row['used'] or row['expires_at']<=time.time() or row['account_mode']!=confirmation[1]
                or row['login']!=confirmation[2] or row['server']!=confirmation[3]):
                raise HTTPException(409,'Close-all confirmation is expired, already used, or bound to a different account')
        for _,target_id,kind,_ in targets:
            unresolved=c.execute("SELECT 1 FROM command_items i JOIN commands cmd ON cmd.id=i.command_id WHERE cmd.pairing_id=? AND i.target_kind=? AND i.target_id=? AND i.operational_status IN ('PENDING','PARTIAL') AND (cmd.ack IS NOT NULL OR cmd.expires_at>?) LIMIT 1",(p['id'],kind,target_id,time.time())).fetchone()
            if unresolved: raise HTTPException(409,'An unresolved destructive operation already exists for this target')
            if kind=='POSITION':
                stop_rows=c.execute("SELECT config,ack,expires_at FROM commands WHERE pairing_id=? AND action='TIGHTEN_POSITION_SL'",(p['id'],)).fetchall()
                for stop_row in stop_rows:
                    try:
                        stop_cfg=json.loads(stop_row['config'])
                        stop_ack=json.loads(stop_row['ack']) if stop_row['ack'] else None
                        stop_outcome=stop_ack.get('outcome') if isinstance(stop_ack,dict) else None
                    except Exception:
                        stop_cfg={}; stop_outcome=None
                    same_position=stop_cfg.get('position_id')==target_id
                    queued_unexpired=(stop_row['ack'] is None and stop_row['expires_at'] is not None and stop_row['expires_at']>time.time())
                    unresolved_unknown=(stop_row['ack'] is not None and stop_outcome not in ('APPLIED','REJECTED'))
                    if same_position and (queued_unexpired or unresolved_unknown):
                        raise HTTPException(409,'A position stop-tightening request is unresolved for this exact position')
        c.execute('INSERT INTO commands(pairing_id,request_id,action,config,expires_at,request_config) VALUES(?,?,?,?,?,?)',
                  (p['id'],x.request_id,x.action,serialized,expiry,raw_config))
        command_id=c.execute('SELECT last_insert_rowid()').fetchone()[0]
        c.executemany('INSERT INTO command_items(command_id,ticket,target_id,target_kind,target_volume) VALUES(?,?,?,?,?)',
                      [(command_id,ticket,target,kind,volume) for ticket,target,kind,volume in targets])
        if confirmation:
            updated=c.execute('UPDATE close_all_confirmations SET used=1 WHERE token_hash=? AND used=0 AND expires_at>?',(confirmation[0],time.time()))
            if updated.rowcount!=1: raise HTTPException(409,'Close-all confirmation was already used or expired')
    return {'id':command_id,'request_id':x.request_id,'action':x.action,'config':config,'status':'queued'}


def issue_market_order_command(x,p):
    """Queue one account-bound phone market order after fresh broker-side checks.

    The phone supplies a requested size bounded by the fresh EA effective lot
    ceiling. The EA recalculates the exact risk/cost-safe size at execution and
    rejects a request that exceeds that live calculation.
    """
    try:
        raw_config=json.dumps(x.config,sort_keys=True,separators=(',',':'),allow_nan=False)
    except (TypeError,ValueError):
        raise HTTPException(422,'Invalid market-order config')
    with tx() as c:
        prior=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
    if prior:
        if prior['action']!=x.action or prior['request_config']!=raw_config:
            raise HTTPException(409,'request_id was already used for a different command payload')
        return {'id':prior['id'],'request_id':prior['request_id'],'action':prior['action'],
                'config':json.loads(prior['config']),'status':'acknowledged' if prior['ack'] else 'queued'}

    require_durable_execution()
    managed,beat=destructive_context(p)
    if managed['account_mode']=='LIVE':
        # LIVE can execute only on the registered Codespaces Main host with its
        # root-attested per-account terminal slot and existing owner confirmation.
        require_main_live_execution()
        require_live_host_isolation(minimum_active_slots=1)
    elif managed['account_mode']!='DEMO':
        raise HTTPException(409,detail={'code':'ACCOUNT_MODE_NOT_SUPPORTED','message':'Phone market orders require a verified DEMO profile or separately authorized LIVE profile'})
    require_terminal_trade_outcome_resolved(beat)
    cfg=x.config
    account=beat.get('account') or {}
    if any((cfg.get('account_login')!=account.get('login'),
            cfg.get('account_server')!=account.get('server'),
            cfg.get('account_mode')!=managed['account_mode'])):
        raise HTTPException(409,detail={'code':'MARKET_ORDER_ACCOUNT_MISMATCH','message':'Order profile does not match the fresh authenticated MT5 account'})
    _require_broker_proven(managed['broker_brand'],managed['account_mode'],
                           account.get('login',''),account.get('server',''),
                           claim=_heartbeat_proof_claim(managed,beat))
    if managed['account_mode']=='LIVE' and not live_authorization_valid(p,managed,beat):
        raise HTTPException(409,detail={'code':'LIVE_AUTHORIZATION_REQUIRED','message':'A current account-bound LIVE lease is required before a real-money order'})
    risk=live_risk_controls(beat)
    if not risk['authorized']:
        raise HTTPException(409,detail={'code':'MARKET_ORDER_RISK_EVIDENCE_INVALID','message':'Fresh EA daily-risk evidence and configured risk caps are required'})
    symbol=cfg.get('symbol')
    side=cfg.get('side')
    if not isinstance(symbol,str) or not re.fullmatch(r'[A-Za-z0-9._-]{1,32}',symbol):
        raise HTTPException(422,'A valid broker symbol is required')
    if side not in ('BUY','SELL'):
        raise HTTPException(422,'Market-order side must be BUY or SELL')
    def finite_positive(value):
        return (isinstance(value,(int,float)) and not isinstance(value,bool)
                and math.isfinite(float(value)) and float(value)>0)
    risk_percent=cfg.get('risk_percent')
    stop_loss=cfg.get('stop_loss')
    take_profit=cfg.get('take_profit')
    expected_bid=cfg.get('expected_bid')
    expected_ask=cfg.get('expected_ask')
    quote_timestamp=cfg.get('quote_timestamp_ms')
    if not finite_positive(risk_percent) or float(risk_percent)>min(0.5,float(risk['risk_percent'])):  # locked 0.5% cap
        raise HTTPException(422,'Requested per-trade risk must be positive and no higher than the current EA risk cap (maximum 0.5%)')
    if not all(finite_positive(v) for v in (stop_loss,take_profit,expected_bid,expected_ask)):
        raise HTTPException(422,'Fresh quote, stop-loss and take-profit prices must be finite and positive')
    if isinstance(quote_timestamp,bool) or not isinstance(quote_timestamp,int) or quote_timestamp<=0:
        raise HTTPException(422,'A canonical MT5 quote timestamp is required')

    config=beat.get('configuration') if isinstance(beat.get('configuration'),dict) else {}
    requested_volume=cfg.get('requested_volume')
    effective_max_volume=config.get('effective_max_volume')
    if not finite_positive(requested_volume) or float(requested_volume)<0.01:
        raise HTTPException(422,detail={'code':'MARKET_ORDER_VOLUME_INVALID',
            'message':'Requested volume must be finite and at least 0.01 lots'})
    if not finite_positive(effective_max_volume) or float(effective_max_volume)<0.01:
        raise HTTPException(409,detail={'code':'MARKET_ORDER_EA_VOLUME_LIMIT_UNAVAILABLE',
            'message':'A fresh EA effective volume ceiling is required before requesting a market order'})
    if float(requested_volume)>float(effective_max_volume)+1e-9:
        raise HTTPException(422,detail={'code':'MARKET_ORDER_VOLUME_CAP_EXCEEDED',
            'message':'Requested volume exceeds the current effective volume ceiling reported by the MT5 EA'})
    configured_symbols=config.get('symbols')
    # The current EA heartbeat publishes one news verdict at a time, for the
    # first configured symbol. Do not trade a different symbol against that
    # unrelated verdict; per-symbol news telemetry is a separate required extension.
    if not isinstance(configured_symbols,list) or not configured_symbols or symbol!=configured_symbols[0]:
        raise HTTPException(409,detail={'code':'MARKET_ORDER_NEWS_SYMBOL_UNVERIFIED',
            'message':'Market orders are limited to the first MT5 EA-configured symbol until per-symbol news telemetry is available'})
    if not heartbeat_news_clear(beat,[symbol]):
        raise HTTPException(409,detail={'code':'MARKET_ORDER_NEWS_NOT_CLEAR','message':'Fresh CLEAR economic-calendar evidence is required for this exact symbol'})

    quotes=fresh_terminal_broker_quotes(beat)
    matches=[q for q in quotes if q['symbol']==symbol and q['timestamp_ms']==quote_timestamp]
    if len(matches)!=1:
        raise HTTPException(409,detail={'code':'MARKET_ORDER_QUOTE_CHANGED','message':'The submitted quote is no longer the exact fresh quote reported by this MT5 terminal'})
    quote=matches[0]
    tolerance=0.5*(10.0**(-quote['digits']))
    if (abs(float(expected_bid)-quote['bid'])>tolerance or
        abs(float(expected_ask)-quote['ask'])>tolerance or quote['age_ms']>BROKER_QUOTE_MAX_AGE_MS):
        raise HTTPException(409,detail={'code':'MARKET_ORDER_QUOTE_CHANGED','message':'MT5 bid/ask has changed or is stale; refresh the quote before submitting'})
    if side=='BUY' and not (float(stop_loss)<quote['ask']<float(take_profit)):
        raise HTTPException(422,'BUY protection must satisfy stop-loss < current ask < take-profit')
    if side=='SELL' and not (float(take_profit)<quote['bid']<float(stop_loss)):
        raise HTTPException(422,'SELL protection must satisfy take-profit < current bid < stop-loss')

    positions=beat.get('open_positions')
    active_orders=beat.get('active_orders')
    _verdict=beat.get('news_verdict') if isinstance(beat.get('news_verdict'),dict) else {}
    _event_ms=_verdict.get('event_time_ms')
    _news_minutes=((float(_event_ms)/1000.0-_forex_gate_now())/60.0
                   if isinstance(_event_ms,(int,float)) and not isinstance(_event_ms,bool) and _event_ms>0
                   else 999.0)  # CLEAR verdict already enforced above
    _gate=_enforce_forex_gate(
        account={'balance':account.get('balance'),'equity':account.get('equity'),
                 'free_margin':account.get('free_margin'),
                 'leverage':account.get('leverage'),
                 'currency':account.get('currency') or 'USD',
                 'connected':bool(beat.get('terminal_connected'))},
        quote=quote,
        positions=positions if isinstance(positions,list) else [],
        pending=len(active_orders) if isinstance(active_orders,list) else 0,
        symbol=symbol, side=side, stop_loss=float(stop_loss),
        take_profit=float(take_profit), risk_percent=float(risk_percent),
        requested_volume=float(requested_volume),
        daily_pnl=account.get('profit_today'), news_minutes=_news_minutes)
    if not isinstance(positions,list) or not isinstance(active_orders,list):
        raise HTTPException(409,'Complete broker position and active-order snapshots are required before a new order')
    max_concurrent=int(risk['max_concurrent_positions'])
    if len(positions)+len(active_orders)>=max_concurrent:
        raise HTTPException(409,detail={'code':'MARKET_ORDER_POSITION_LIMIT','message':'The configured maximum concurrent-position and pending-order limit is already reached'})
    now_epoch=time.time()
    expiry=now_epoch+20
    queued_config={
        'account_login':account['login'],'account_server':account['server'],'account_mode':managed['account_mode'],
        'symbol':symbol,'side':side,'risk_percent':float(risk_percent),
        'requested_volume':float(requested_volume),
        'stop_loss':float(stop_loss),'take_profit':float(take_profit),
        'expected_bid':quote['bid'],'expected_ask':quote['ask'],
        'quote_timestamp_ms':quote['timestamp_ms'],'expires_at_epoch':int(expiry),
        'forex_gate':_gate,
    }
    serialized=json.dumps(queued_config,separators=(',',':'),allow_nan=False)
    with tx(True) as c:
        _require_host_accepting_commands(c)
        pending_orders=c.execute("SELECT config,ack,expires_at FROM commands WHERE pairing_id=? AND action='PLACE_MARKET_ORDER'",(p['id'],)).fetchall()
        for pending in pending_orders:
            try:
                pending_config=json.loads(pending['config'])
                pending_ack=json.loads(pending['ack']) if pending['ack'] else None
                pending_outcome=pending_ack.get('outcome') if isinstance(pending_ack,dict) else None
            except Exception:
                pending_config={}; pending_outcome=None
            same_symbol=pending_config.get('symbol')==symbol
            expiry_active=(pending['expires_at'] is not None and pending['expires_at']>time.time())
            queued_unexpired=(pending['ack'] is None and expiry_active)
            unresolved_unknown=(pending['ack'] is not None and pending_outcome not in ('APPLIED','REJECTED'))
            just_applied=(pending['ack'] is not None and pending_outcome=='APPLIED' and expiry_active)
            if same_symbol and (queued_unexpired or unresolved_unknown or just_applied):
                raise HTTPException(409,detail={'code':'MARKET_ORDER_ALREADY_PENDING','message':'A market-order command for this symbol is queued or has an unresolved broker result; do not submit another'})
        concurrent=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
        if concurrent:
            if concurrent['action']!=x.action or concurrent['request_config']!=raw_config:
                raise HTTPException(409,'request_id was already used for a different command payload')
            return {'id':concurrent['id'],'request_id':concurrent['request_id'],'action':concurrent['action'],
                    'config':json.loads(concurrent['config']),'status':'acknowledged' if concurrent['ack'] else 'queued'}
        c.execute('''INSERT INTO commands(pairing_id,request_id,action,config,expires_at,request_config,host_generation)
                     VALUES(?,?,?,?,?,?,?)''',
                  (p['id'],x.request_id,x.action,serialized,expiry,raw_config,HOST_GENERATION))
        command_id=c.execute('SELECT last_insert_rowid()').fetchone()[0]
    return {'id':command_id,'request_id':x.request_id,'action':x.action,'config':queued_config,'status':'queued'}



def issue_position_stop_command(x,p):
    """Queue a stop-loss-only change that strictly reduces or preserves account risk."""
    try:
        raw_config=json.dumps(x.config,sort_keys=True,separators=(',',':'),allow_nan=False)
    except (TypeError,ValueError):
        raise HTTPException(422,'Invalid position stop config')
    with tx() as c:
        prior=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
    if prior:
        if prior['action']!=x.action or prior['request_config']!=raw_config:
            raise HTTPException(409,'request_id was already used for a different command payload')
        return {'id':prior['id'],'request_id':prior['request_id'],'action':prior['action'],
                'config':json.loads(prior['config']),'status':'acknowledged' if prior['ack'] else 'queued'}

    require_durable_execution()
    managed,beat=destructive_context(p)
    if managed['account_mode']=='LIVE':
        require_live_host_isolation(minimum_active_slots=1)
    require_terminal_trade_outcome_resolved(beat)
    if managed['account_mode']=='LIVE' and not live_authorization_valid(p,managed,beat):
        raise HTTPException(409,detail={'code':'LIVE_AUTHORIZATION_REQUIRED','message':'A current account-bound LIVE lease is required before changing a real-money position stop'})
    cfg=x.config
    account=beat.get('account') or {}
    if any((cfg.get('account_login')!=account.get('login'),
            cfg.get('account_server')!=account.get('server'),
            cfg.get('account_mode')!=managed['account_mode'])):
        raise HTTPException(409,detail={'code':'POSITION_STOP_ACCOUNT_MISMATCH','message':'Protection request does not match the current MT5 account'})
    ticket=cfg.get('ticket')
    if not isinstance(ticket,str) or snapshot_ticket(ticket)!=ticket:
        raise HTTPException(422,'A canonical positive MT5 position ticket is required')
    def finite_number(value, allow_zero=False):
        return (isinstance(value,(int,float)) and not isinstance(value,bool)
                and math.isfinite(float(value)) and (float(value)>=0 if allow_zero else float(value)>0))
    expected_stop=cfg.get('expected_stop_loss')
    new_stop=cfg.get('new_stop_loss')
    quote_timestamp=cfg.get('quote_timestamp_ms')
    expected_bid=cfg.get('expected_bid')
    expected_ask=cfg.get('expected_ask')
    if (not finite_number(expected_stop,True) or not finite_number(new_stop) or
        not finite_number(expected_bid) or not finite_number(expected_ask) or
        isinstance(quote_timestamp,bool) or not isinstance(quote_timestamp,int) or quote_timestamp<=0):
        raise HTTPException(422,'Stop price and current broker quote must be finite and positive')
    positions=beat.get('open_positions')
    if not isinstance(positions,list):
        raise HTTPException(409,'A complete broker position snapshot is required before editing protection')
    matches=[item for item in positions if isinstance(item,dict) and snapshot_ticket(item.get('ticket'))==ticket]
    if len(matches)!=1:
        raise HTTPException(409,detail={'code':'POSITION_STOP_TICKET_CHANGED','message':'The exact open position ticket is no longer present'})
    position=matches[0]
    symbol=position.get('symbol')
    direction=str(position.get('direction') or position.get('side') or position.get('type','')).upper()
    current_stop=position.get('stop_loss')
    if (not isinstance(symbol,str) or not symbol or direction not in ('BUY','SELL') or
        not finite_number(current_stop,True)):
        raise HTTPException(409,'The selected MT5 position snapshot is incomplete')
    if cfg.get('symbol')!=symbol or str(cfg.get('direction','')).upper()!=direction:
        raise HTTPException(409,detail={'code':'POSITION_STOP_IDENTITY_CHANGED','message':'The selected position symbol or direction changed; refresh before editing'})
    quotes=fresh_terminal_broker_quotes(beat)
    quote_matches=[q for q in quotes if q['symbol']==symbol and q['timestamp_ms']==quote_timestamp]
    if len(quote_matches)!=1:
        raise HTTPException(409,detail={'code':'POSITION_STOP_QUOTE_CHANGED','message':'The selected position quote has changed or is stale; refresh before editing SL'})
    quote=quote_matches[0]
    tolerance=0.5*(10.0**(-quote['digits']))
    if (abs(float(expected_stop)-float(current_stop))>tolerance or
        abs(float(expected_bid)-quote['bid'])>tolerance or
        abs(float(expected_ask)-quote['ask'])>tolerance or quote['age_ms']>BROKER_QUOTE_MAX_AGE_MS):
        raise HTTPException(409,detail={'code':'POSITION_STOP_SNAPSHOT_CHANGED','message':'Position SL or broker quote changed; refresh before retrying'})
    if direction=='BUY':
        tighter=float(expected_stop)<=0 or float(new_stop)>float(expected_stop)+tolerance
        price_valid=float(new_stop)<quote['bid']
    else:
        tighter=float(expected_stop)<=0 or float(new_stop)<float(expected_stop)-tolerance
        price_valid=float(new_stop)>quote['ask']
    if not tighter or not price_valid:
        raise HTTPException(422,detail={'code':'POSITION_STOP_MUST_TIGHTEN','message':'The new stop must strictly reduce or establish protection and stay on the broker-valid side of price; widening/removing a stop is blocked'})
    position_id=snapshot_ticket(position.get('position_id') or ticket)
    if not position_id:
        raise HTTPException(409,'The selected position identity is unavailable')
    if cfg.get('position_id')!=position_id:
        raise HTTPException(409,detail={'code':'POSITION_STOP_IDENTITY_CHANGED','message':'The selected broker position identifier changed; refresh before editing'})
    now_epoch=time.time()
    expiry=now_epoch+20
    queued_config={
        'account_login':account['login'],'account_server':account['server'],'account_mode':managed['account_mode'],
        'ticket':ticket,'position_id':position_id,'symbol':symbol,'direction':direction,
        'expected_stop_loss':float(current_stop),'new_stop_loss':float(new_stop),
        'expected_bid':quote['bid'],'expected_ask':quote['ask'],
        'quote_timestamp_ms':quote['timestamp_ms'],'expires_at_epoch':int(expiry),
    }
    serialized=json.dumps(queued_config,separators=(',',':'),allow_nan=False)
    with tx(True) as c:
        _require_host_accepting_commands(c)
        unresolved=c.execute('''SELECT 1 FROM command_items i JOIN commands cmd ON cmd.id=i.command_id
            WHERE cmd.pairing_id=? AND i.target_id=? AND i.operational_status IN ('PENDING','PARTIAL')
            AND (cmd.ack IS NOT NULL OR cmd.expires_at>?) LIMIT 1''',(p['id'],position_id,time.time())).fetchone()
        if unresolved:
            raise HTTPException(409,'A close or other unresolved operation is already queued for this position')
        pending_stops=c.execute("SELECT config,ack,expires_at FROM commands WHERE pairing_id=? AND action='TIGHTEN_POSITION_SL'",(p['id'],)).fetchall()
        for pending in pending_stops:
            try:
                pending_config=json.loads(pending['config'])
                pending_ack=json.loads(pending['ack']) if pending['ack'] else None
                ack_outcome=pending_ack.get('outcome') if isinstance(pending_ack,dict) else None
                pending_ticket=pending_config.get('ticket')
            except Exception:
                ack_outcome=None; pending_ticket=''
            queued_unexpired=(pending['ack'] is None and pending['expires_at'] is not None and pending['expires_at']>time.time())
            unresolved_unknown=(pending['ack'] is not None and ack_outcome not in ('APPLIED','REJECTED'))
            if pending_ticket==ticket and (queued_unexpired or unresolved_unknown):
                raise HTTPException(409,detail={'code':'POSITION_STOP_ALREADY_PENDING','message':'A stop-tightening request for this exact position is still unresolved; do not submit another'})
        concurrent=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
        if concurrent:
            if concurrent['action']!=x.action or concurrent['request_config']!=raw_config:
                raise HTTPException(409,'request_id was already used for a different command payload')
            return {'id':concurrent['id'],'request_id':concurrent['request_id'],'action':concurrent['action'],
                    'config':json.loads(concurrent['config']),'status':'acknowledged' if concurrent['ack'] else 'queued'}
        c.execute('''INSERT INTO commands(pairing_id,request_id,action,config,expires_at,request_config,host_generation)
                     VALUES(?,?,?,?,?,?,?)''',
                  (p['id'],x.request_id,x.action,serialized,expiry,raw_config,HOST_GENERATION))
        command_id=c.execute('SELECT last_insert_rowid()').fetchone()[0]
    return {'id':command_id,'request_id':x.request_id,'action':x.action,'config':queued_config,'status':'queued'}



def _require_file_live_authorization(p,m,claim,login,server):
    """Server-side LIVE gate for the file-bridge (Wine) route.

    The typed CONFIRM REAL TRADE flow (authorize_live) is the only writer of
    pairings.live_authorized_*; require that lease here too, bound to the
    exact MASTER LIVE login/server in the fresh claim. UI confirmation alone
    must never be the enforcement.
    """
    ok=bool(
        m and not m['revoked'] and m['access_type']=='MASTER'
        and m['account_mode']=='LIVE' and claim and claim.get('connected')
        and claim.get('account_mode')=='LIVE'
        and str(claim.get('login'))==str(login) and str(claim.get('server'))==str(server)
        and p['live_authorized_until'] is not None and p['live_authorized_until']>time.time()
        and str(p['live_authorized_login'])==str(login)
        and str(p['live_authorized_server'])==str(server)
    )
    if not ok:
        raise HTTPException(409,detail={'code':'LIVE_AUTHORIZATION_REQUIRED','message':'Type CONFIRM REAL TRADE for this exact LIVE account before START or opening an order'})

def _conveyed_live_lease(p,login,server):
    """Lease fields for the EA file command, only when the server lease is
    currently valid and bound to this exact login/server; else zeros so
    the EA clears any stale lease (fail closed)."""
    ok=(p['live_authorized_until'] is not None and p['live_authorized_until']>time.time()
        and str(p['live_authorized_login'])==str(login)
        and str(p['live_authorized_server'])==str(server))
    if not ok:
        return {'live_authorized_until':0,'live_authorized_login':'','live_authorized_server':''}
    return {'live_authorized_until':int(p['live_authorized_until']),
            'live_authorized_login':str(login),'live_authorized_server':str(server)}

def _validate_file_position_command(x,claim,login,server,mode):
    """Mirror the HTTP Place/close/tighten gates on the file-bridge route
    using the fresh claim. Returns the normalized config written to the EA.
    Magic scope: only Bot-owned (managed_by_ea) positions/orders."""
    cfg=x.config
    if not isinstance(cfg,dict):
        raise HTTPException(422,'Invalid command config')
    if (str(cfg.get('account_login',''))!=str(login) or str(cfg.get('account_server',''))!=str(server)
            or str(cfg.get('account_mode','')).upper()!=mode):
        raise HTTPException(409,detail={'code':'FILE_COMMAND_ACCOUNT_MISMATCH',
            'message':'Command account/server/mode does not match the fresh terminal claim'})
    def finite_positive(v):
        return isinstance(v,(int,float)) and not isinstance(v,bool) and math.isfinite(float(v)) and float(v)>0
    positions=[q for q in (claim.get('positions') or []) if isinstance(q,dict)]
    managed=[q for q in positions if q.get('managed_by_ea') is True]
    quotes={q.get('symbol'):q for q in (claim.get('broker_quotes') or []) if isinstance(q,dict)}
    expiry=int(time.time())+20
    base={'account_login':str(login),'account_server':str(server),'account_mode':mode,
          'expires_at_epoch':expiry}
    if x.action=='PLACE_MARKET_ORDER':
        symbol=cfg.get('symbol'); side=str(cfg.get('side','')).upper()
        if not isinstance(symbol,str) or not symbol or len(symbol)>64 or side not in ('BUY','SELL'):
            raise HTTPException(422,'A valid broker symbol and side are required')
        configured=claim.get('symbols') or []
        if symbol not in configured:
            raise HTTPException(409,detail={'code':'FILE_ORDER_SYMBOL_NOT_CONFIGURED',
                'message':'Order symbol is not a terminal-resolved locked-universe symbol in the EA claim'})
        for field in ('risk_percent','requested_volume','stop_loss','take_profit','expected_bid','expected_ask'):
            if not finite_positive(cfg.get(field)):
                raise HTTPException(422,f'{field} must be finite and positive')
        cap=claim.get('risk_percent')
        if not finite_positive(cap) or float(cfg['risk_percent'])>min(0.5,float(cap))+1e-9:  # locked 0.5% cap
            raise HTTPException(422,'Requested risk exceeds the EA-configured per-trade cap')
        sizing=claim.get('sizing') if isinstance(claim.get('sizing'),dict) else {}
        vol_cap=sizing.get('volume_cap')
        if float(cfg['requested_volume'])<0.01 or (finite_positive(vol_cap) and float(cfg['requested_volume'])>float(vol_cap)+1e-9):
            raise HTTPException(422,'Requested volume is below 0.01 or exceeds the EA volume ceiling')
        quote=quotes.get(symbol)
        stamp=cfg.get('quote_timestamp_ms')
        if (not quote or isinstance(stamp,bool) or not isinstance(stamp,int)
                or quote.get('timestamp_ms')!=stamp
                or abs(float(cfg['expected_bid'])-float(quote.get('bid',0)))>1e-9
                or abs(float(cfg['expected_ask'])-float(quote.get('ask',0)))>1e-9):
            raise HTTPException(409,detail={'code':'FILE_ORDER_QUOTE_CHANGED',
                'message':'Submitted quote is not the exact fresh quote in the terminal claim'})
        bid,ask=float(quote['bid']),float(quote['ask'])
        if side=='BUY' and not (float(cfg['stop_loss'])<ask<float(cfg['take_profit'])):
            raise HTTPException(422,'BUY protection must satisfy stop-loss < ask < take-profit')
        if side=='SELL' and not (float(cfg['take_profit'])<bid<float(cfg['stop_loss'])):
            raise HTTPException(422,'SELL protection must satisfy take-profit < bid < stop-loss')
        max_concurrent=claim.get('max_concurrent_positions') or 0
        if max_concurrent and len(managed)>=int(max_concurrent):
            raise HTTPException(409,'Bot concurrent-position limit already reached')
        # Unified forex gate (manual carrier + DEMO_TEST included; no
        # bypass): live account/spec/market from the fresh claim.
        _gate=_enforce_forex_gate(
            account={'balance':claim.get('balance'),'equity':claim.get('equity'),
                     'free_margin':claim.get('free_margin'),
                     'leverage':claim.get('leverage'),
                     'currency':claim.get('currency') or 'USD',
                     'connected':bool(claim.get('connected'))},
            quote=quote, positions=positions,
            pending=len([o for o in (claim.get('orders') or []) if isinstance(o,dict)]),
            symbol=symbol, side=side,
            stop_loss=float(cfg['stop_loss']), take_profit=float(cfg['take_profit']),
            risk_percent=float(cfg['risk_percent']),
            requested_volume=float(cfg['requested_volume']),
            daily_pnl=claim.get('daily_pnl'),
            news_minutes=_news_minutes_from_claim(claim,symbol))
        out={**base,'symbol':symbol,'side':side,'risk_percent':float(cfg['risk_percent']),
                'requested_volume':float(cfg['requested_volume']),
                'stop_loss':float(cfg['stop_loss']),'take_profit':float(cfg['take_profit']),
                'expected_bid':bid,'expected_ask':ask,'quote_timestamp_ms':stamp,
                'forex_gate':_gate}
        if cfg.get('manual_journal') is True:
            # Carrier flag only (Telegram journal sender): it grants no
            # risk-cap or symbol relaxation on this branch.
            out['manual_journal']=True
        if cfg.get('demo_test') is True:
            # Narrow labelled DEMO TEST exception (2026-12-28): a test
            # order may pass while autonomous entries stay
            # scan-only/paused. DEMO only, exactly the 0.01 minimum
            # lot, explicit label required by the EA. It never flips
            # scan_only and stays outside manual/forward samples.
            if mode!='DEMO' or abs(float(cfg['requested_volume'])-0.01)>1e-9:
                raise HTTPException(422,'DEMO TEST requires DEMO mode and exactly 0.01 lot')
            if cfg.get('test_label') not in (None,'DEMO_TEST'):
                raise HTTPException(422,'DEMO TEST requires test_label DEMO_TEST')
            out['demo_test']=True
            out['test_label']='DEMO_TEST'
        if cfg.get('htf_demo_test') is True:
            # HTF Demo test (2026-12-29): DEMO ONLY hard-refuse
            # LIVE, exact +1R plan, 0.25% risk cap. EA re-checks
            # mode/plan/blended-RR/cost_R/$6 risk before sending.
            # Never flips scan_only (autonomous brain stays off).
            if mode!='DEMO':
                raise HTTPException(422,'HTF Demo test is DEMO only; LIVE refused')
            if cfg.get('management_plan')!='HTF_PARTIAL_BE_1R':
                raise HTTPException(422,'HTF Demo test requires HTF_PARTIAL_BE_1R plan')
            if float(cfg['risk_percent'])>0.25+1e-9:
                raise HTTPException(422,'HTF Demo test risk exceeds 0.25% cap')
            out['htf_demo_test']=True
            out['test_label']='HTF_DEMO_TEST'
        if isinstance(cfg.get('management_plan'),str) and cfg['management_plan']:
            out['management_plan']=cfg['management_plan'][:64]
        if finite_positive(cfg.get('planned_entry')):
            out['planned_entry']=float(cfg['planned_entry'])
        if cfg.get('shift_stops_to_fill') is True:
            out['shift_stops_to_fill']=True
        return out
    if x.action=='TIGHTEN_POSITION_SL':
        ticket=snapshot_ticket(cfg.get('ticket')); position_id=snapshot_ticket(cfg.get('position_id'))
        if not ticket or not position_id:
            raise HTTPException(422,'Canonical ticket and position_id are required')
        matches=[q for q in managed if snapshot_ticket(q.get('ticket'))==ticket
                 and snapshot_ticket(q.get('position_id'))==position_id]
        if len(matches)!=1:
            raise HTTPException(409,detail={'code':'FILE_TIGHTEN_NOT_BOT_OWNED',
                'message':'Exact Bot-owned position is not present in the fresh claim (magic scope)'})
        pos=matches[0]; symbol=pos.get('symbol'); direction=str(pos.get('direction','')).upper()
        if cfg.get('symbol')!=symbol or str(cfg.get('direction','')).upper()!=direction:
            raise HTTPException(409,'Position symbol/direction changed; refresh before editing')
        expected=cfg.get('expected_stop_loss'); new_stop=cfg.get('new_stop_loss')
        if not (isinstance(expected,(int,float)) and not isinstance(expected,bool)
                and math.isfinite(float(expected)) and float(expected)>=0) or not finite_positive(new_stop):
            raise HTTPException(422,'Stop prices must be finite; new stop positive')
        if abs(float(expected)-float(pos.get('stop_loss') or 0))>1e-9:
            raise HTTPException(409,'Position SL changed since review; refresh before editing')
        quote=quotes.get(symbol); stamp=cfg.get('quote_timestamp_ms')
        if (not quote or isinstance(stamp,bool) or not isinstance(stamp,int)
                or quote.get('timestamp_ms')!=stamp
                or not finite_positive(cfg.get('expected_bid')) or not finite_positive(cfg.get('expected_ask'))
                or abs(float(cfg['expected_bid'])-float(quote.get('bid',0)))>1e-9
                or abs(float(cfg['expected_ask'])-float(quote.get('ask',0)))>1e-9):
            raise HTTPException(409,'Position quote changed or stale; refresh before editing SL')
        bid,ask=float(quote['bid']),float(quote['ask'])
        tighter=(direction=='BUY' and (float(expected)<=0 or float(new_stop)>float(expected)) and float(new_stop)<bid) or \
                (direction=='SELL' and (float(expected)<=0 or float(new_stop)<float(expected)) and float(new_stop)>ask)
        if not tighter:
            raise HTTPException(422,detail={'code':'POSITION_STOP_MUST_TIGHTEN',
                'message':'Only a strictly tighter stop on the broker-valid side is allowed; widening/removing is blocked'})
        return {**base,'ticket':ticket,'position_id':position_id,'symbol':symbol,'direction':direction,
                'expected_stop_loss':float(expected),'new_stop_loss':float(new_stop),
                'expected_bid':bid,'expected_ask':ask,'quote_timestamp_ms':stamp}
    if x.action in ('CLOSE_POSITION_SELECTED','CLOSE_ALL','CANCEL_PENDING_SELECTED','CANCEL_EA_PENDING'):
        supplied=cfg.get('tickets')
        if x.action=='CANCEL_EA_PENDING':
            orders=[o for o in (claim.get('orders') or []) if isinstance(o,dict) and o.get('managed_by_ea') is True]
            tickets=[snapshot_ticket(o.get('ticket')) for o in orders]
            if not tickets or any(not t for t in tickets):
                raise HTTPException(409,'No Bot-owned pending orders in the fresh claim')
            return {**base,'tickets':tickets}
        if not isinstance(supplied,list) or not supplied or any(not isinstance(t,str) for t in supplied):
            raise HTTPException(422,'Exact canonical tickets are required')
        tickets=[snapshot_ticket(t) for t in supplied]
        if any(not t for t in tickets) or len(set(tickets))!=len(tickets):
            raise HTTPException(422,'Tickets must be unique canonical positive ids')
        if x.action=='CANCEL_PENDING_SELECTED':
            if len(tickets)!=1:
                raise HTTPException(422,'Exactly one pending-order ticket is required')
            orders=[o for o in (claim.get('orders') or []) if isinstance(o,dict) and o.get('managed_by_ea') is True]
            if tickets[0] not in {snapshot_ticket(o.get('ticket')) for o in orders}:
                raise HTTPException(409,'Pending order is not Bot-owned in the fresh claim (magic scope)')
            return {**base,'tickets':tickets}
        managed_ids={snapshot_ticket(q.get('position_id')) for q in managed}
        if x.action=='CLOSE_POSITION_SELECTED':
            if len(tickets)!=1 or tickets[0] not in managed_ids:
                raise HTTPException(409,detail={'code':'FILE_CLOSE_NOT_BOT_OWNED',
                    'message':'Selected position is not Bot-owned in the fresh claim (magic scope)'})
        else:  # CLOSE_ALL: exact Bot-owned set + one-use confirmation (consumed by caller)
            if set(tickets)!=managed_ids or not managed_ids:
                raise HTTPException(409,'Close-all tickets do not exactly match Bot-owned positions in the fresh claim')
            if not isinstance(cfg.get('confirmation'),str) or not cfg.get('confirmation'):
                raise HTTPException(422,'Close-all requires a one-use confirmation token')
            return {**base,'tickets':tickets,'confirmation':cfg['confirmation']}
        return {**base,'tickets':tickets}
    raise HTTPException(422,'Unsupported file-bridge action')

def _file_position_command(x,p):
    """File-bridge (Wine) route for close/tighten/manual-order: EA WebRequest
    is blocked, so write the command file and ack from the fresh claim.
    Same gates as the HTTP routes; the EA re-checks at execution."""
    try:
        raw_config=json.dumps(x.config,sort_keys=True,separators=(',',':'),allow_nan=False)
    except (TypeError,ValueError):
        raise HTTPException(422,'Invalid command config')
    with tx() as c:
        prior=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
    if prior:
        if prior['action']!=x.action or prior['request_config']!=raw_config:
            raise HTTPException(409,'request_id was already used for a different command payload')
        return {'id':prior['id'],'request_id':prior['request_id'],'action':prior['action'],
                'config':json.loads(prior['config']),'status':'acknowledged' if prior['ack'] else 'queued'}
    with tx() as c:
        m=c.execute('SELECT access_type,revoked,account_mode,broker_brand,login_enc,server_enc FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
    if not m or m['revoked'] or m['access_type']!='MASTER': return None
    try:
        _fernet,_=managed_config()
        _login=_fernet.decrypt(m['login_enc']).decode(); _server=_fernet.decrypt(m['server_enc']).decode()
    except Exception:
        return None
    _claim,_prof=_file_claim_match(m['broker_brand'],m['account_mode'],_login,_server)
    if not _claim: return None
    if x.action in OPENING_ACTIONS:
        _require_broker_proven(m['broker_brand'],m['account_mode'],_login,_server,claim=_claim)
    if m['account_mode']=='LIVE':
        require_main_live_execution()
        if x.action in OPENING_ACTIONS: _require_file_live_authorization(p,m,_claim,_login,_server)
    if not _file_trade_ready(_claim):
        raise HTTPException(409,'Terminal trade permission is off: enable Algo Trading in MT5, then try again')
    _config=_validate_file_position_command(x,_claim,_login,_server,m['account_mode'])
    _serialized=json.dumps(_config,separators=(',',':'),allow_nan=False)
    with tx(True) as c:
        if x.action=='CLOSE_ALL':
            _row=c.execute('SELECT * FROM close_all_confirmations WHERE token_hash=? AND pairing_id=?',
                           (digest(_config['confirmation']),p['id'])).fetchone()
            if (not _row or _row['used'] or _row['expires_at']<=time.time()
                    or _row['account_mode']!=m['account_mode'] or _row['login']!=_login
                    or _row['server']!=_server):
                raise HTTPException(409,'Close-all confirmation is expired, already used, or bound to a different account')
            _used=c.execute('UPDATE close_all_confirmations SET used=1 WHERE token_hash=? AND used=0 AND expires_at>?',
                            (digest(_config['confirmation']),time.time()))
            if _used.rowcount!=1:
                raise HTTPException(409,'Close-all confirmation was already used or expired')
        c.execute('INSERT INTO commands(pairing_id,request_id,action,config,expires_at,request_config,host_generation) VALUES(?,?,?,?,?,?,?)',
                  (p['id'],x.request_id,x.action,_serialized,time.time()+30,raw_config,HOST_GENERATION))
        _r=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
    _base_tick=int(_claim.get('tick_count') or 0)
    _base_tickets={str(q.get('ticket')) for q in (_claim.get('positions') or []) if isinstance(q,dict) and q.get('managed_by_ea') is True}
    _base_deals={str(q.get('position_id')) for q in (_claim.get('closed_deals') or []) if isinstance(q,dict)}
    # Write exactly once, only for the newly inserted command.
    file_bridge.write_command(_prof['command_path'],
        {'action':x.action,'request_id':x.request_id,'trading_enabled':False,'config':_config,
         'issued_at':int(time.time()),**_conveyed_live_lease(p,_login,_server)})
    _tickets=[str(t) for t in (_config.get('tickets') or ([_config.get('ticket')] if _config.get('ticket') else []))]
    _ack=None
    for _ in range(40):
        time.sleep(0.25)
        _c2,_=_file_claim_match(m['broker_brand'],m['account_mode'],_login,_server)
        if not _c2: continue
        _consumed=not os.path.exists(_prof['command_path'])
        _fresh=_consumed and int(_c2.get('tick_count') or 0)>_base_tick
        _pos=_c2.get('positions') or []
        _managed=[q for q in _pos if isinstance(q,dict) and q.get('managed_by_ea') is True]
        _open={str(q.get('ticket')) for q in _managed}|{str(q.get('position_id')) for q in _managed}
        if x.action in ('CLOSE_POSITION_SELECTED','CLOSE_ALL') and _tickets and not (_open & set(_tickets)):
            _ack={'outcome':'APPLIED','message':f"Closed Bot-owned position(s) via file bridge; managed_open={len(_managed)}"}; break
        if x.action in ('CANCEL_PENDING_SELECTED','CANCEL_EA_PENDING'):
            _orders={str(o.get('ticket')) for o in (_c2.get('orders') or []) if isinstance(o,dict)}
            if _tickets and not (_orders & set(_tickets)):
                _ack={'outcome':'APPLIED','message':'Cancelled Bot-owned pending order(s) via file bridge'}; break
        if x.action=='TIGHTEN_POSITION_SL':
            _hit=[q for q in _managed if str(q.get('ticket')) in _tickets or str(q.get('position_id')) in _tickets]
            if _hit and abs(float(_hit[0].get('stop_loss') or 0)-float(_config.get('new_stop_loss') or 0))<1e-9:
                _ack={'outcome':'APPLIED','message':'Stop-loss tightened via file bridge'}; break
        if x.action=='PLACE_MARKET_ORDER':
            _new=[q for q in _managed if str(q.get('ticket')) not in _base_tickets
                  and q.get('symbol')==_config.get('symbol')
                  and str(q.get('direction') or '').upper()==str(_config.get('side') or '').upper()]
            if _new:
                _ack={'outcome':'APPLIED','message':f"Order FILLED via file bridge; ticket={_new[0].get('ticket')} open_positions={len(_pos)}"}; break
            # Filled and already closed before the ack poll (EA
            # session-end management, 2026-12-28 DEMO TEST): a new
            # closed deal for this symbol/side is fill proof too.
            _deals=[q for q in (_c2.get('closed_deals') or []) if isinstance(q,dict)
                    and str(q.get('position_id')) not in _base_deals
                    and q.get('symbol')==_config.get('symbol')
                    and str(q.get('direction') or '').upper()==str(_config.get('side') or '').upper()]
            if _deals:
                _ack={'outcome':'APPLIED','message':f"Order FILLED and CLOSED via file bridge; ticket={_deals[0].get('position_id')} profit={_deals[0].get('profit')} open_positions={len(_pos)}"}; break
        if _fresh and _c2.get('last_error') and 'FILECMD' in str(_c2.get('last_error')):
            _ack={'outcome':'REJECTED','message':str(_c2.get('last_error'))[:240]}; break
    if _ack:
        with tx(True) as c:
            c.execute('UPDATE commands SET ack=? WHERE id=? AND ack IS NULL',(json.dumps(_ack,separators=(',',':')),_r['id']))
            _r=c.execute('SELECT * FROM commands WHERE id=?',(_r['id'],)).fetchone()
    return {'id':_r['id'],'request_id':_r['request_id'],'action':_r['action'],'config':json.loads(_r['config']),'status':'acknowledged' if _r['ack'] else 'queued'}

@app.post('/v1/app/commands',status_code=202)
def command(x:Command,authorization:str|None=Header(default=None)):
    p=auth(authorization,'app')
    with tx() as c: _require_host_accepting_commands(c)
    check_json(x.config)
    linux_host_report()
    if host_lifecycle_state()['host_shutdown_pending'] and x.action in ('START','RESUME'):
        raise HTTPException(409,detail={'code':'HOST_SHUTDOWN_PENDING','message':'The Codespaces hard lifetime is approaching; new entries and resumes are blocked while the safety stop is active'})
    # A non-durable diagnostic deployment may still deliver a narrowly scoped
    # safety stop to a terminal already paired in the current process. It must
    # never create a new START/RESUME or a destructive trading command.
    safety_actions = {'STOP','PAUSE','EMERGENCY_STOP','SET_ANALYZER_CHART'}
    if not execution_storage_available() and x.action not in safety_actions:
        raise HTTPException(503, detail={'code':'NON_DURABLE_STORAGE','message':'Only STOP, PAUSE and EMERGENCY_STOP are available on non-durable storage'})
    try: uuid.UUID(x.request_id)
    except ValueError: raise HTTPException(422,'request_id must be a UUID')
    if x.action in DESTRUCTIVE_ACTIONS or x.action in OPENING_ACTIONS or x.action in POSITION_MANAGEMENT_ACTIONS:
        _file_result=_file_position_command(x,p)
        if _file_result is not None: return _file_result
    if x.action in DESTRUCTIVE_ACTIONS: return issue_destructive_command(x,p)
    if x.action in OPENING_ACTIONS: return issue_market_order_command(x,p)
    if x.action in POSITION_MANAGEMENT_ACTIONS: return issue_position_stop_command(x,p)
    if x.action not in ('START','STOP','PAUSE','RESUME','EMERGENCY_STOP','SET_ANALYZER_CHART'): raise HTTPException(422,'Invalid action')
    with tx() as c:
        m=c.execute('SELECT access_type,revoked,account_mode,broker_brand,login_enc,server_enc FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
    if x.action in ('START','STOP','PAUSE','RESUME','EMERGENCY_STOP') and m and not m['revoked']:
        try:
            _fernet,_=managed_config()
            _login=_fernet.decrypt(m['login_enc']).decode(); _server=_fernet.decrypt(m['server_enc']).decode()
        except Exception:
            _login=_server=''
        _claim,_prof=_file_claim_match(m['broker_brand'],m['account_mode'],_login,_server) if _login else (None,None)
        if _claim:
            if x.action in ('START','RESUME'):
                # START scan_only is authoritative (EA sets it from this
                # config); RESUME exemption requires the EA claim itself
                # to report scan_only, never the app's word alone.
                _scan_only=(x.config.get('scan_only') is True and
                            (x.action=='START' or _claim.get('scan_only') is True))
                if not _scan_only:
                    _require_broker_proven(m['broker_brand'],m['account_mode'],_login,_server,claim=_claim)
                if m['account_mode']=='LIVE' and not _scan_only:
                    require_main_live_execution()
                    _require_file_live_authorization(p,m,_claim,_login,_server)
                # Scan-only places no order (EA-enforced): zero-balance
                # Live and unproven brokers must still scan/prove 17/17,
                # so balance + trade-permission gates apply to execution
                # START/RESUME only, matching the non-file path.
                if not _scan_only:
                    if not _file_trade_ready(_claim):
                        raise HTTPException(409,'Terminal trade permission is off: enable Algo Trading in MT5, then tap START again')
                    if not (_claim.get('balance') or 0)>0:
                        raise HTTPException(409,'Account balance is not available from the terminal yet')
            _raw=json.dumps(x.config,sort_keys=True,separators=(',',':'),allow_nan=False)
            _serialized=json.dumps(x.config,separators=(',',':'),allow_nan=False)
            with tx(True) as c:
                _prior=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
                if _prior and (_prior['action']!=x.action or _prior['request_config']!=_raw):
                    raise HTTPException(409,'request_id was already used for a different command payload')
                _is_new=_prior is None
                if _is_new:
                    c.execute('INSERT INTO commands(pairing_id,request_id,action,config,expires_at,request_config,host_generation) VALUES(?,?,?,?,?,?,?)',
                              (p['id'],x.request_id,x.action,_serialized,time.time()+30,_raw,HOST_GENERATION))
                _r=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
            if _is_new and not _r['ack']:
                file_bridge.write_command(_prof['command_path'],
                    {'action':x.action,'request_id':x.request_id,'trading_enabled':x.action in ('START','RESUME'),
                     'config':x.config,'issued_at':int(time.time()),**_conveyed_live_lease(p,_login,_server)})
                _want={'START':'RUNNING','RESUME':'RUNNING','PAUSE':'PAUSED','STOP':'STOPPED','EMERGENCY_STOP':'STOPPED'}[x.action]
                _ack=None
                for _ in range(40):
                    time.sleep(0.25)
                    _claim2,_=_file_claim_match(m['broker_brand'],m['account_mode'],_login,_server)
                    if _claim2 and _claim2.get('ea_state')==_want:
                        if x.action in ('STOP','EMERGENCY_STOP') and (_claim2.get('managed_positions') or 0)>0: continue
                        _ack={'outcome':'APPLIED','state':_want,'message':f"EA {_want} via file bridge; open_positions={len(_claim2.get('positions') or [])} balance={_claim2.get('balance')}"}
                        break
                    if _claim2 and x.action in ('START','RESUME') and _claim2.get('ea_state')=='STOPPED' and _claim2.get('last_error'):
                        _ack={'outcome':'REJECTED','state':'STOPPED','message':str(_claim2.get('last_error'))[:240]}; break
                if _ack:
                    with tx(True) as c:
                        c.execute('UPDATE commands SET ack=? WHERE id=? AND ack IS NULL',(json.dumps(_ack,separators=(',',':')),_r['id']))
                        _r=c.execute('SELECT * FROM commands WHERE id=?',(_r['id'],)).fetchone()
            return {'id':_r['id'],'request_id':_r['request_id'],'action':_r['action'],'config':json.loads(_r['config']),'status':'acknowledged' if _r['ack'] else 'queued'}
    if x.action in ('START','RESUME'):
        if not m: raise HTTPException(409,'Managed account provisioning is required before trading can be enabled')
        # Scan-only is the zero-balance LIVE mode: the EA may scan every
        # Market Watch symbol but Place() refuses every order. It needs no
        # LIVE confirmation and no worker job because no execution is allowed.
        beat=fresh_heartbeat(p)
        _beat_scan_only=bool(beat and isinstance(beat.get('configuration'),dict)
                             and beat['configuration'].get('scan_only') is True)
        scan_only = x.config.get('scan_only') is True and (x.action=='START' or _beat_scan_only)
        if not scan_only:
            try:
                _fernet2,_=managed_config()
                _login2=_fernet2.decrypt(m['login_enc']).decode(); _server2=_fernet2.decrypt(m['server_enc']).decode()
            except Exception:
                _login2=_server2=''
            _require_broker_proven(m['broker_brand'],m['account_mode'],_login2,_server2,
                                   claim=_heartbeat_proof_claim(m,beat))
        if m['account_mode']=='LIVE' and not scan_only: require_main_live_execution()
        with tx() as c: job=c.execute("SELECT status FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1",(p['id'],)).fetchone()
        account=beat.get('account',{}) if beat else {}
        live_ok=(m['account_mode']!='LIVE' or scan_only or live_authorization_valid(p,m,beat))
        symbols=resolve_start_news_symbols(x.config,beat)
        job_ok = bool(job and job['status']=='READY')
        if (m['revoked'] or m['access_type']!='MASTER' or m['account_mode'] not in ('DEMO','LIVE') or
                not execution_state_eligible(beat) or symbols is None or not beat.get('terminal_connected') or
                (not scan_only and not beat.get('trade_allowed')) or not terminal_identity_matches(p,m['account_mode'],beat) or
                (not scan_only and (not job_ok or not live_ok))):
            raise HTTPException(409,'Managed execution is not authorized to start or resume: account profile, MASTER access, eligible EA state, verified identity/mode, fresh heartbeat, worker readiness, trade permission and explicit LIVE confirmation are required')
    serialized=json.dumps(x.config,separators=(',',':'),allow_nan=False)
    with tx(True) as c:
        _require_host_accepting_commands(c)
        c.execute('INSERT OR IGNORE INTO commands(pairing_id,request_id,action,config,host_generation) VALUES(?,?,?,?,?)',(p['id'],x.request_id,x.action,serialized,HOST_GENERATION))
        r=c.execute('SELECT * FROM commands WHERE pairing_id=? AND request_id=?',(p['id'],x.request_id)).fetchone()
        if r['action']!=x.action or r['config']!=serialized: raise HTTPException(409,'request_id was already used for a different command payload')
    return {'id':r['id'],'request_id':r['request_id'],'action':r['action'],'config':json.loads(r['config']),'status':'acknowledged' if r['ack'] else 'queued'}
@app.get('/v1/terminal/commands')
def poll(cursor:int=Query(default=0,ge=0),authorization:str|None=Header(default=None)):
    p=auth(authorization,'terminal')
    with tx() as c:
        if HOST_PROFILE=='EPHEMERAL':
            account=c.execute('SELECT account_mode FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
            mode=account['account_mode'] if account else 'UNVERIFIED'
            blocked=c.execute("SELECT id FROM commands WHERE pairing_id=? AND action IN ('START','RESUME') AND ack IS NULL AND (host_generation IS NULL OR host_generation!=?)",(p['id'],HOST_GENERATION)).fetchall()
            for row in blocked:
                c.execute('UPDATE commands SET ack=? WHERE id=? AND ack IS NULL',
                          (json.dumps({'outcome':'REJECTED','state':'STOPPED','message':'EPHEMERAL_HOST_RESTART_RECONCILE_REQUIRED','code':'EPHEMERAL_HOST_RESTART_RECONCILE_REQUIRED'},separators=(',',':')),row['id']))
        if execution_storage_available():
            rows=c.execute('SELECT * FROM commands WHERE pairing_id=? AND (id>? OR ack IS NULL) AND (expires_at IS NULL OR expires_at>?) ORDER BY id',(p['id'],cursor,time.time())).fetchall()
        else:
            # Never deliver a previously queued START/RESUME from an ephemeral
            # database. Keep emergency stop controls available as a safe fallback.
            rows=c.execute("SELECT * FROM commands WHERE pairing_id=? AND action IN ('STOP','PAUSE','EMERGENCY_STOP','SET_ANALYZER_CHART') AND (id>? OR ack IS NULL) AND (expires_at IS NULL OR expires_at>?) ORDER BY id",(p['id'],cursor,time.time())).fetchall()
        if HOST_PROFILE=='EPHEMERAL':
            rows=[r for r in rows if r['action'] not in ('START','RESUME') or
                  (r['host_generation']==HOST_GENERATION and mode in ('DEMO','LIVE'))]
    commands=[{'id':r['id'],'request_id':r['request_id'],'action':r['action'],'config':json.loads(r['config']),**({'expires_at':r['config'] and json.loads(r['config']).get('expires_at')} if r['expires_at'] is not None else {})} for r in rows]
    return {'cursor':max([cursor]+[r['id'] for r in rows]),'commands':commands}
@app.post('/v1/terminal/commands/{command_id}/ack')
def acknowledge(command_id:int,x:Ack,authorization:str|None=Header(default=None)):
    p=auth(authorization,'terminal')
    if x.outcome not in ('APPLIED','REJECTED','UNKNOWN') or x.state not in ('READY','RUNNING','PAUSED','STOPPED','ERROR'): raise HTTPException(422,'Invalid acknowledgement')
    with tx(True) as c:
        r=c.execute('SELECT * FROM commands WHERE id=? AND pairing_id=?',(command_id,p['id'])).fetchone()
        if not r: raise HTTPException(404,'Command not found')
        if not execution_storage_available() and r['action'] not in ('STOP','PAUSE','EMERGENCY_STOP','SET_ANALYZER_CHART'):
            raise HTTPException(503, detail={'code':'NON_DURABLE_STORAGE','message':'Only safety-stop acknowledgements are accepted on non-durable storage'})
        if r['expires_at'] is not None and r['expires_at']<=time.time() and not r['ack']: raise HTTPException(410,'Command expired')
        if r['action'] in DESTRUCTIVE_ACTIONS:
            items=c.execute('SELECT ticket FROM command_items WHERE command_id=? ORDER BY rowid',(command_id,)).fetchall()
            requested=[i['ticket'] for i in items]
            if x.results is None or any(result.status not in ('APPLIED','REJECTED','UNKNOWN') for result in x.results): raise HTTPException(422,'Per-ticket results are required for destructive commands')
            if not x.results: raise HTTPException(422,'At least one per-ticket result is required')
            try: result_tickets=[canonical_ticket(result.ticket) for result in x.results]
            except HTTPException: raise
            if len(result_tickets)!=len(set(result_tickets)) or set(result_tickets)!=set(requested): raise HTTPException(422,'Acknowledgement must contain exactly one result for every requested ticket')
            prior_ack=json.loads(r['ack']) if r['ack'] else None
            previous={item['ticket']:item for item in (prior_ack or {}).get('results',[])}
            incoming={result.ticket:result for result in x.results}
            effective={}
            upgrades=set()
            for ticket in requested:
                old=previous.get(ticket,{'status':'UNKNOWN','message':'No result returned for this ticket'})
                new=incoming.get(ticket)
                if not new:
                    effective[ticket]={'ticket':ticket,'status':old['status'],'message':old.get('message','')}
                    continue
                old_status=old['status']; new_status=new.status
                if old_status in ('APPLIED','REJECTED') and new_status!=old_status:
                    raise HTTPException(409,'Per-ticket terminal result cannot be downgraded or changed after finalization')
                if old_status=='UNKNOWN' and new_status in ('APPLIED','REJECTED'): upgrades.add(ticket)
                effective[ticket]={'ticket':ticket,'status':new_status,'message':new.message}
            if x.outcome=='APPLIED' and any(effective[t]['status']!='APPLIED' for t in requested): raise HTTPException(422,'Overall APPLIED requires every ticket result to be APPLIED')
            if x.outcome=='REJECTED' and all(effective[t]['status']=='APPLIED' for t in requested): raise HTTPException(422,'Overall REJECTED conflicts with all per-ticket results')
            statuses={effective[t]['status'] for t in requested}
            merged_outcome='APPLIED' if statuses=={'APPLIED'} else ('REJECTED' if statuses=={'REJECTED'} else 'UNKNOWN')
            ack=json.dumps({'outcome':merged_outcome,'state':x.state,'message':x.message,'results':[effective[t] for t in requested]},separators=(',',':'))
            if r['ack'] and not upgrades and all(effective[t]['status']==previous[t]['status'] for t in requested):
                return {'id':command_id,'acknowledged':True}
            current_seq=c.execute('SELECT heartbeat_seq FROM pairings WHERE id=?',(p['id'],)).fetchone()['heartbeat_seq']
            for ticket,result in effective.items():
                if not r['ack'] or ticket in upgrades:
                    c.execute('UPDATE command_items SET ack_status=?,message=?,ack_heartbeat_seq=?,operational_status=? WHERE command_id=? AND ticket=?',
                              (result['status'],result['message'],current_seq,'REJECTED' if result['status']=='REJECTED' else 'PENDING',command_id,ticket))
            c.execute('UPDATE commands SET ack=? WHERE id=?',(ack,command_id))
            return {'id':command_id,'acknowledged':True}
        expected_state={'START':'RUNNING','RESUME':'RUNNING','PAUSE':'PAUSED','STOP':'STOPPED','EMERGENCY_STOP':'STOPPED'}.get(r['action'])
        if x.outcome=='APPLIED' and expected_state is not None and x.state!=expected_state:
            raise HTTPException(422,'Applied acknowledgement state does not match command action')
        prior_ack=json.loads(r['ack']) if r['ack'] else None
        if prior_ack:
            prior_outcome=prior_ack.get('outcome')
            if prior_outcome in ('APPLIED','REJECTED'):
                if x.outcome!=prior_outcome:
                    raise HTTPException(409,'Final command acknowledgement cannot be changed')
                return {'id':command_id,'acknowledged':True}
            if prior_outcome=='UNKNOWN':
                if x.outcome=='UNKNOWN':
                    return {'id':command_id,'acknowledged':True}
                if x.outcome not in ('APPLIED','REJECTED'):
                    raise HTTPException(409,'UNKNOWN acknowledgement can only be upgraded to a final result')
            else:
                raise HTTPException(409,'Stored command acknowledgement is invalid; manual reconciliation is required')
        ack=json.dumps({'outcome':x.outcome,'state':x.state,'message':x.message},separators=(',',':'))
        c.execute('UPDATE commands SET ack=? WHERE id=?',(ack,command_id))
        if notifications is not None and x.outcome=='APPLIED' and r['action'] in ('START','RESUME','STOP','PAUSE','EMERGENCY_STOP'):
            try:
                account=json.loads(p['account'] or '{}')
            except (TypeError,ValueError):
                account={}
            started=r['action'] in ('START','RESUME')
            notifications.enqueue(c,p['id'],'bot.started' if started else 'bot.stopped',{
                'login':str(account.get('login') or ''),
                'server':str(account.get('server') or ''),
                'account_mode':str(account.get('account_mode') or ''),
                'status':x.state,
            },f"bot:{p['id']}:{command_id}:{r['action']}:{x.state}")
    return {'id':command_id,'acknowledged':True}
@app.post('/v1/terminal/heartbeat')
def heartbeat(x:Heartbeat,authorization:str|None=Header(default=None)):
    require_durable_execution()
    p=auth(authorization,'terminal'); check_json(x.model_dump())
    if x.state not in ('READY','RUNNING','PAUSED','STOPPED','ERROR'): raise HTTPException(422,'Invalid state')
    try: dt=datetime.fromisoformat(x.timestamp.replace('Z','+00:00'))
    except Exception: raise HTTPException(422,'Invalid UTC timestamp')
    if dt.tzinfo is None or abs((now()-dt.astimezone(timezone.utc)).total_seconds())>STALE: raise HTTPException(422,'Stale or future heartbeat timestamp')
    expected=json.loads(p['account'])
    if x.account.account_mode not in ('DEMO','LIVE') or any(getattr(x.account,k)!=expected.get(k) for k in ('login','server','company','currency','account_mode')):
        with tx(True) as c:
            c.execute('UPDATE pairings SET heartbeat=NULL,live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL WHERE id=?',(p['id'],))
            c.execute("UPDATE worker_jobs SET status='FAILED',error_code='TERMINAL_IDENTITY_MISMATCH',error_message='Terminal identity or account mode changed' WHERE pairing_id=? AND kind='PROVISION' AND status='READY'",(p['id'],))
        raise HTTPException(409,'Terminal account identity or mode mismatch')
    payload=x.model_dump(); payload['account']=x.account.model_dump(); payload['open_positions']=[v.model_dump() for v in x.open_positions]; payload['closed_deals']=[v.model_dump() for v in x.closed_deals]; payload['timestamp']=iso(dt.astimezone(timezone.utc))
    with tx() as c:
        _broker_row=c.execute('SELECT broker_brand FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
    log_ea_connected('heartbeat', x.account.login, x.account.server, x.account.account_mode, x.state,
                     _broker_row['broker_brand'] if _broker_row else '', force=True)
    # The Bot EA heartbeat already carries the same verified Market Watch
    # quotes/candles. Mirror them into the read-only Analyzer feed so the
    # Analyzer works when only DestinedFXTraderEA is attached.
    try:
        _apply_analyzer_market_heartbeat(AnalyzerMarketHeartbeat(
            terminal_connected=bool(x.terminal_connected),
            account_login=str(x.account.login), account_server=str(x.account.server),
            account_mode=str(x.account.account_mode),
            symbols=[str(q.symbol) for q in x.broker_quotes],
            broker_quotes=[q.model_dump() for q in x.broker_quotes],
            broker_candles=[c.model_dump() for c in x.broker_candles],
        ), int(time.time()*1000))
    except Exception:
        # A malformed optional market payload must not reject a valid trade heartbeat.
        pass
    for cancelled_ticket in x.cancelled_order_tickets: canonical_ticket(cancelled_ticket)
    previous_connected=None
    if p['heartbeat']:
        try:
            previous_connected=bool(json.loads(p['heartbeat']).get('terminal_connected'))
        except (TypeError,ValueError):
            previous_connected=None
    with tx(True) as c:
        c.execute('UPDATE pairings SET heartbeat=?,heartbeat_seq=heartbeat_seq+1 WHERE id=?',(json.dumps(payload,separators=(',',':'),allow_nan=False),p['id']))
        seq=c.execute('SELECT heartbeat_seq FROM pairings WHERE id=?',(p['id'],)).fetchone()['heartbeat_seq']
        if notifications is not None and previous_connected is not None and previous_connected != bool(x.terminal_connected):
            notifications.enqueue(c,p['id'],
                'terminal.connected' if x.terminal_connected else 'terminal.disconnected',
                {'login':str(x.account.login),'server':str(x.account.server),
                 'account_mode':str(x.account.account_mode),
                 'status':'CONNECTED' if x.terminal_connected else 'DISCONNECTED'},
                f"terminal:{p['id']}:{seq}:{bool(x.terminal_connected)}")
        managed=c.execute('SELECT * FROM managed_accounts WHERE pairing_id=?',(p['id'],)).fetchone()
        job=c.execute("SELECT * FROM worker_jobs WHERE pairing_id=? ORDER BY created DESC LIMIT 1",(p['id'],)).fetchone()
        if (managed and not managed['revoked'] and managed['account_mode']=='LIVE'
            and not live_risk_controls(payload)['authorized']):
            # Risk evidence loss or a breached EA daily-loss guard immediately removes the lease.
            c.execute('UPDATE pairings SET live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL WHERE id=?',(p['id'],))
            c.execute('UPDATE live_challenges SET used=1 WHERE pairing_id=? AND used=0',(p['id'],))
            c.execute('UPDATE live_session_challenges SET used=1 WHERE pairing_id=? AND used=0',(p['id'],))
        if (managed and not managed['revoked'] and managed['access_type']=='MASTER' and managed['account_mode']==x.account.account_mode
            and broker_company_matches(managed['broker_brand'],x.account.company)
            and job and job['status']=='READY' and x.terminal_connected and terminal_identity_matches(p,managed['account_mode'],payload)):
            received=time.time()
            ingest_trade_ledger(c,p['id'],x.account.account_mode,payload,received)
            reconcile_command_items(c,p['id'],payload,seq)
            worker=c.execute('SELECT generation,status,expires_at FROM worker_identities WHERE worker_id=?',(job['worker_id'],)).fetchone() if job['worker_id'] else None
            if (x.account.account_mode=='DEMO' and worker and worker['status']=='ACTIVE' and
                worker['expires_at']>received and x.state in ('READY','RUNNING') and x.trade_allowed and
                managed['credential_generation']):
                record_demo_soak_heartbeat(c,p,managed,job,worker,payload,received,dt.astimezone(timezone.utc).date().isoformat())
        # Heartbeats establish terminal telemetry only.  A heartbeat must never
        # promote a provisioning job: after lease expiry, an old terminal could
        # otherwise mark a job reclaimed by another worker as READY.  Only the
        # lease-owning worker's authenticated status poll may perform that
        # transition (see worker_job_status above).
    with tx() as c:
        row=c.execute('SELECT live_authorized_until,live_authorized_login,live_authorized_server FROM pairings WHERE id=?',(p['id'],)).fetchone()
    live_until=row['live_authorized_until'] if row and x.account.account_mode=='LIVE' and row['live_authorized_login']==x.account.login and row['live_authorized_server']==x.account.server else None
    if live_until is not None and live_until <= time.time(): live_until=None
    return {'accepted':True,'received_at':iso(),'live_authorized_until':live_until}
@app.delete('/v1/app/pairing')
def revoke_pairing(authorization:str|None=Header(default=None)):
    # Disable the old terminal immediately, but retain the app token for one
    # read-only revocation-status route until the worker proves process death.
    p=auth(authorization,'app',allow_revoked=True)
    with tx(True) as c:
        c.execute('UPDATE managed_accounts SET revoked=1,login_enc=?,server_enc=?,password_enc=? WHERE pairing_id=?',('', '', '', p['id']))
        existing=c.execute("SELECT id,status FROM worker_jobs WHERE pairing_id=? AND kind='REVOKE' ORDER BY created DESC LIMIT 1",(p['id'],)).fetchone()
        if existing and existing['status'] in ('QUEUED','LEASED','PROVISIONING','AUTHENTICATING','REVOKED'):
            job_id=existing['id']
        else:
            job_id=str(uuid.uuid4())
            c.execute("INSERT INTO worker_jobs(id,pairing_id,kind,status,created) VALUES(?,?,'REVOKE','QUEUED',?)",(job_id,p['id'],time.time()))
        c.execute('UPDATE pairings SET revocation_pending=1,terminal_hash=NULL,consumed=1,heartbeat=NULL,live_authorized_until=NULL,live_authorized_login=NULL,live_authorized_server=NULL WHERE id=?',(p['id'],))
        c.execute('DELETE FROM commands WHERE pairing_id=?',(p['id'],))
    return {'revoked':True,'deprovision_queued':True,'job_id':job_id}


@app.get('/v1/app/pairing/revocation-status')
def pairing_revocation_status(authorization:str|None=Header(default=None)):
    p=auth(authorization,'app',allow_revoked=True)
    with tx() as c:
        job=c.execute("SELECT id,status,error_code FROM worker_jobs WHERE pairing_id=? AND kind='REVOKE' ORDER BY created DESC LIMIT 1",(p['id'],)).fetchone()
    if not job:
        return {'status':'NOT_REQUESTED','terminal_stopped':False}
    status=job['status']
    if status=='QUEUED' and p['revocation_pending']:
        # File-bridge host has no managed worker to claim REVOKE; pairing is
        # already revoked server-side, so logout must not hang 180s.
        return {'job_id':job['id'],'status':'REVOKED','terminal_stopped':True,'error_code':''}
    return {
        'job_id':job['id'],
        'status':status,
        'terminal_stopped':status=='REVOKED',
        'error_code':job['error_code'] or '',
    }
