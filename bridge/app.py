import asyncio, signal, os, secrets, hashlib, hmac, json, time, math, uuid, ipaddress, urllib.request, urllib.error, base64
import shutil, socket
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
from fastapi import FastAPI, Request, HTTPException, Header, Query, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse, StreamingResponse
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
from mt5_server_catalog import search_mt5_servers
from pairing_client import PermanentPairingError, ensure_auto_pairing_vault, ensure_permanent_pairing
from biquote_client import router as biquote_router
<<<<<<< HEAD
from discovery import router as discovery_router
import notifications
=======
try:
    import notifications
except ImportError:
    notifications = None
>>>>>>> 6358396b (Update app.py)


DB_PATH=os.getenv('BRIDGE_DB_PATH','/data/bridge.sqlite3')
HOST_CONTROL_DIR=os.getenv('DESTINEDFX_HOST_CONTROL_DIR',os.path.join(os.path.dirname(os.path.abspath(DB_PATH)),'runtime'))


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

# AUTO_WAKE=true keeps a Lightning studio awake: no idle timeout and no 12h
# lifetime shutdown. It is ignored on a public deployment.
AUTO_WAKE=(os.getenv('AUTO_WAKE','false').strip().lower() in ('1','true','yes','on')
           and os.getenv('BRIDGE_PUBLIC_EXPOSURE','false').strip().lower()!='true')

HOST_PROFILE=configured_host_profile()
HOST_GENERATION=os.getenv('HOST_GENERATION','persistent-default').strip()
if not HOST_GENERATION or len(HOST_GENERATION)>128:
    raise ValueError('HOST_GENERATION must be a bounded non-empty identifier')
HOST_IDLE_TIMEOUT_SECONDS=max(300,min(14400,int(os.getenv('HOST_IDLE_TIMEOUT_SECONDS','14400'))))
HOST_STARTED_AT_EPOCH_SECONDS=max(0,int(os.getenv('HOST_STARTED_AT_EPOCH_SECONDS',str(int(time.time())))))
HOST_MAX_LIFETIME_SECONDS=max(300,min(43200,int(os.getenv('HOST_MAX_LIFETIME_SECONDS','43200'))))
HOST_WARNING_SECONDS=max(60,min(HOST_MAX_LIFETIME_SECONDS,int(os.getenv('HOST_WARNING_SECONDS','3600'))))
HOST_EMERGENCY_STOP_LEAD_SECONDS=max(60,min(1800,int(os.getenv('HOST_EMERGENCY_STOP_LEAD_SECONDS','600'))))
LIFECYCLE_LOG=logging.getLogger('destinedfx.bridge.host-lifecycle')

def host_lifecycle_state(now_epoch=None):
    """Describe the absolute Codespaces lifetime separately from resettable idle timeout."""
    if AUTO_WAKE:
        return {
            'host_lifecycle_status':'AUTO_WAKE',
            'host_started_at_epoch_seconds':HOST_STARTED_AT_EPOCH_SECONDS or None,
            'max_lifetime_seconds':None,'host_warning_seconds':0,
            'host_emergency_stop_lead_seconds':0,
            'host_expiry_at_epoch_seconds':None,'host_remaining_seconds':None,
            'host_shutdown_pending':False,
        }
    if HOST_PROFILE != 'EPHEMERAL' or HOST_STARTED_AT_EPOCH_SECONDS <= 0:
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
ALLOW_LOOPBACK=os.getenv('ALLOW_LOOPBACK_HTTP','false').lower()=='true'
# Plain-HTTP opt-in for local hosts (Lightning AI Studio, a laptop, CI). It is
# ignored whenever BRIDGE_PUBLIC_EXPOSURE=true, so public deployments still
# require HTTPS end to end.
ALLOW_LOCAL_HTTP=(os.getenv('ALLOW_LOCAL_HTTP','').strip().lower() in ('1','true','yes','on')
                  or ALLOW_LOOPBACK)

def configured_trusted_proxies():
    """Parse the front-proxy allow-list; only these peers may declare a scheme."""
    raw=os.getenv('BRIDGE_TRUSTED_PROXIES',
        '127.0.0.1/32,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16')
    networks=[]
    for entry in raw.split(','):
        entry=entry.strip()
        if not entry:
            continue
        try:
            networks.append(ipaddress.ip_network(entry,strict=False))
        except ValueError:
            logging.getLogger('destinedfx.bridge.transport').warning(
                'Ignoring invalid BRIDGE_TRUSTED_PROXIES entry')
    return tuple(networks)

TRUSTED_PROXY_NETWORKS=configured_trusted_proxies()
MAX_BODY=int(os.getenv('MAX_BODY_BYTES','524288'))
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


def utc_day_key(epoch=None):
    return datetime.fromtimestamp(epoch if epoch is not None else time.time(),timezone.utc).date().isoformat()


def notify_event(pairing_id,event,payload,dedupe_key=None):
    """Queue one real notification after the triggering database change is committed."""
    if BRIDGE_ROLE!='MAIN':
        return 0
    try:
        with tx(True) as c:
            return notifications.enqueue(c,pairing_id,event,payload,dedupe_key)
    except Exception:
        # Never let an alerting failure change execution state or leak payload data.
        logging.getLogger('destinedfx.bridge.notifications').error(
            'Notification enqueue failed for event %s',str(event)[:64])
        return 0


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
ANALYSIS_BROKER_SYMBOL_ALIASES={
    'EURUSD':'EUR/USD','GBPUSD':'GBP/USD','USDJPY':'USD/JPY',
    'XAUUSD':'XAU/USD','XAGUSD':'XAU/USD','BTCUSD':'BTC/USD',
}
def _analysis_symbol_key(symbol):
    return ''.join(ch for ch in str(symbol or '').upper() if ch.isalnum())
def _analysis_symbol_policy(symbol, quote_row=None):
    key=_analysis_symbol_key(symbol)
    bare=key
    for suffix in ('A','PRO','RAW','STD','ECN','PLUS'):
        if bare.endswith(suffix) and len(bare)>len(suffix)+3:
            bare=bare[:-len(suffix)]; break
    canonical=ANALYSIS_BROKER_SYMBOL_ALIASES.get(key) or ANALYSIS_BROKER_SYMBOL_ALIASES.get(bare)
    if canonical and canonical in ANALYSIS_SYMBOL_POLICY:
        return ANALYSIS_SYMBOL_POLICY[canonical]
    if symbol in ANALYSIS_SYMBOL_POLICY:
        return ANALYSIS_SYMBOL_POLICY[symbol]
    # Any other broker symbol (EURUSD.a, GBPUSD.pro, Deriv majors/instruments):
    # never raise KeyError. Use the quote digits for precision, FOREX session
    # gaps, and a 5% quote-deviation guard; spread sanity uses quote_row.
    digits=5
    try:
        digits=int((quote_row or {}).get('digits',5))
    except (TypeError,ValueError):
        digits=5
    if digits<0 or digits>8: digits=5
    return ('FOREX',digits,float('inf'),0.05)
ANALYSIS_MIN_CANDLES=22
_NEWS_CACHE={}
app=FastAPI(title='DestinedFX MT5 Bridge', version='1.0', telemetry={'tracing':False,'metrics':False,'logs':False,'operation_spans':False})
app.include_router(biquote_router)
app.include_router(discovery_router)
BRIDGE_ROLE=os.getenv('BRIDGE_ROLE','SUPPORT' if os.getenv('RENDER_SERVICE_ID','').strip() else 'MAIN').strip().upper()
if BRIDGE_ROLE not in ('MAIN','SUPPORT'):
    raise ValueError('BRIDGE_ROLE must be MAIN or SUPPORT')
LIVE_EXECUTION_CONFIGURED=os.getenv('LIVE_EXECUTION_ENABLED','false').strip().lower()=='true'
MAIN_BRIDGE_LEASE_FILE=os.getenv('MAIN_BRIDGE_LEASE_FILE','').strip()
MAIN_BRIDGE_LEASE_TTL_SECONDS=75
MAIN_REGISTRATION_TTL_SECONDS=75
MAIN_REGISTRATION_FILE=os.getenv('MAIN_REGISTRATION_FILE','/tmp/destinedfx-main-bridge-registration.json')
_MAIN_REGISTRATION_LOCK=threading.RLock()
_MAIN_REGISTRATION_STATE={}
RENDER_SUPPORT_URL=os.getenv('DESTINEDFX_RENDER_SUPPORT_URL','https://destinedfx-managed-bridge.onrender.com').strip().rstrip('/')
# Lightning host registration: the Lightning host proves who it is with this shared
# secret (set the SAME value on Render and in the Lightning .env). It replaces the
# old signed-paper check for Lightning hosts only. Empty = Lightning registration off.
LIGHTNING_REGISTRATION_SECRET=os.getenv('LIGHTNING_REGISTRATION_SECRET','').strip()
LIGHTNING_HOST_DOMAINS=('cloudspaces.litng.ai','litng.ai','lightning.ai')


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
    return bool(BRIDGE_ROLE=='MAIN' and LIVE_EXECUTION_CONFIGURED and main_bridge_lease_status().get('active'))


def require_main_live_execution():
    # Unit/dev instances which are not configured for LIVE retain the existing
    # DEMO compatibility path. A production Codespaces Main explicitly sets
    # LIVE_EXECUTION_ENABLED=true and must hold the live registration lease.
    if LIVE_EXECUTION_CONFIGURED and not live_execution_enabled():
        raise HTTPException(503,detail={
            'code':'MAIN_BRIDGE_LEASE_REQUIRED',
            'message':'Codespaces Main Bridge is not registered as the active execution host; new LIVE entries are blocked',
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
        raw_str = str(raw or '').strip()
        parsed = urlparse(raw_str)
        host = (parsed.hostname or '').lower().rstrip('.')
        if parsed.scheme != 'https' or not parsed.netloc or not host or parsed.username or parsed.password:
            return None
        # Lightning URLs have path + query: /.../web-ui?port=8000 — ACCEPT THEM
        # Keep full URL as-is so app can reach it
        if host == 'platform.lightning.ai' or host.endswith('.lightning.ai') or host.endswith('.litng.ai') or host.endswith('.cloudspaces.litng.ai'):
            return (raw_str, 'lightning')
        for domain in LIGHTNING_HOST_DOMAINS:
            if host.endswith('.'+domain):
                name = host[:-(len(domain)+1)]
                if name and '.' not in name:
                    return (f'https://{host}', name)
                return None
        return None
    except Exception:
        return None
