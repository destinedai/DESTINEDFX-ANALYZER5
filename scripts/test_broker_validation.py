#!/usr/bin/env python3
"""Read-only MT5 broker validation: catalogue exact-match for every
broker/mode, plus DNS/TCP only where the provider publishes a host:port.

FBS/Exness/Deriv/XS publish account-specific MT5 server *labels*
(e.g. FBS-Real, Exness-MT5Trial10), not DNS hostnames: the provider
docs direct the user to the exact label in their Personal Area / the
MT5 broker search, and the terminal resolves the label to access
points through its server catalogue (servers.dat). Probing such a
label as a hostname, or inventing/scraping an IP:port for it, would
be fake validation. The required, provable check for those profiles
is therefore: (1) config labels exactly match the app catalogue
(Mt5ServerCatalog.kt), and (2) the bundled merged terminal catalogue
seed the bridge auto-installs is present and matches its pinned
size/SHA-256/genuine header. That is a PASS, not a skip -- and it
fails closed if either evidence check fails.
"""
import argparse, base64, hashlib, json, os, re, socket, sys
from datetime import datetime, timezone
from pathlib import Path

ROOT=Path(__file__).resolve().parents[1]
CONFIG=ROOT/"scripts/broker_validation_config.json"
SPECS=ROOT/"app/src/main/java/com/example/data/broker/BrokerLoginSpec.kt"
CATALOG=ROOT/"app/src/main/java/com/example/data/broker/Mt5ServerCatalog.kt"
EXPECTED={"FBS_MT5","EXNESS_MT5","HFM_MT5","DERIV_MT5","XS_MT5"}
ORDER=("FBS_MT5","EXNESS_MT5","HFM_MT5","DERIV_MT5","XS_MT5")
LABELS={"FBS_MT5":"FBS","EXNESS_MT5":"Exness","HFM_MT5":"HFM","DERIV_MT5":"Deriv MT5","XS_MT5":"XS MT5"}
CATALOGUE_PASS="PASS (catalogue exact-match; DNS/TCP N/A - label, not hostname)"
SEED_B64=ROOT/"bridge/catalogue_seeds/merged-servers.dat.b64"
SEED_PIN_SOURCE=ROOT/"bridge/catalogue_seed.py"

def read_mt5_specs():
    source=SPECS.read_text(encoding="utf-8")
    pattern=re.compile(
        r'BrokerLoginSpec\(\s*id\s*=\s*"(?P<id>[^"]+)".*?'
        r'connector\s*=\s*LoginConnector\.(?P<connector>[A-Z0-9_]+)',
        re.DOTALL,
    )
    return {
        m["id"] for m in pattern.finditer(source)
        if m["connector"] == "MT5_TERMINAL" and "$" not in m["id"]
    }


def app_catalog_labels():
    source=CATALOG.read_text(encoding="utf-8")
    brokers=("DERIV","HFM","EXNESS","FBS","XS")
    labels={}
    for index,broker in enumerate(brokers):
        start=source.index(f'"{broker}" to listOf(')
        end=(source.index(f'"{brokers[index+1]}" to listOf(')
             if index+1<len(brokers) else source.index("\n    )\n",start))
        block=source[start:end]
        # demoBoth(...) labels exist on MT4 and MT5 (e.g. FBS-Demo), so
        # they are MT5 catalogue labels too; demoMt4/liveMt4 stay excluded.
        labels[broker]={"demo":re.findall(r'(?:demo|demoBoth)\("([^"]+)"',block),
                        "real":re.findall(r'live\("([^"]+)"',block)}
    return labels

def validate_catalog(data):
    errors=[]
    actual=read_mt5_specs()
    configured={str(item.get("spec_id","")) for item in data.get("brokers",[])}
    if actual!=EXPECTED:
        errors.append(f"Repository MT5 catalog mismatch: expected {sorted(EXPECTED)}, found {sorted(actual)}")
    if configured!=EXPECTED or len(data.get("brokers",[]))!=len(EXPECTED):
        errors.append(f"Config must contain exactly {sorted(EXPECTED)}; found {sorted(configured)}")
    catalogue=app_catalog_labels()
    for broker in data.get("brokers",[]):
        bid=broker.get("spec_id","<missing>")
        sources=broker.get("source_urls")
        if (not isinstance(sources,list) or not sources
                or not all(isinstance(x,str) and x.startswith("https://") for x in sources)):
            errors.append(f"{bid}: source_urls must list provider evidence URLs")
        if not str(broker.get("endpoint_research","")).strip():
            errors.append(f"{bid}: endpoint_research evidence is required")
        for mode in ("demo","real"):
            entry=broker.get(mode)
            if not isinstance(entry,dict):
                errors.append(f"{bid} {mode}: missing mode config")
                continue
            labels=entry.get("server_names")
            endpoints=entry.get("network_endpoints",[])
            if not isinstance(labels,list) or not labels or not all(isinstance(x,str) and x.strip() for x in labels):
                errors.append(f"{bid} {mode}: missing server label")
            else:
                if len(set(labels))!=len(labels):
                    errors.append(f"{bid} {mode}: duplicate server labels {labels}")
                brand=str(broker.get("brand_id","")).upper()
                expected=catalogue.get(brand,{}).get(mode,[])
                if not expected:
                    errors.append(f"{bid} {mode}: no app catalogue labels parsed for brand {brand!r}")
                elif labels!=expected:
                    errors.append(f"{bid} {mode}: server labels must exactly match app catalogue {expected}; found {labels}")
            if not isinstance(endpoints,list):
                errors.append(f"{bid} {mode}: network_endpoints must be a list")
                continue
            if not endpoints and not str(entry.get("network_note","")).strip():
                errors.append(f"{bid} {mode}: catalogue-only profile needs a network_note")
            for endpoint in endpoints:
                host=endpoint.get("host")
                port=endpoint.get("port")
                if (not isinstance(host,str) or not host.strip() or "://" in host or "/" in host or ":" in host
                    or not isinstance(port,int) or not 1<=port<=65535):
                    errors.append(f"{bid} {mode}: invalid endpoint {endpoint!r}")
                if endpoint.get("server_label") not in (labels or []):
                    errors.append(f"{bid} {mode}: endpoint server_label {endpoint.get('server_label')!r} not in server_names")
    return errors

def verify_catalogue_seed():
    """Evidence the bridge's auto-installed terminal catalogue is intact.

    Decodes the bundled merged servers.dat seed and checks it against
    the size/SHA-256 pinned in bridge/catalogue_seed.py plus the
    genuine MetaQuotes header. Genuine catalogues are obfuscated, so
    this does NOT claim any single label is readable inside it; exact
    label presence is proven by terminal sign-in (broker proof gate).
    """
    try:
        pin_source=SEED_PIN_SOURCE.read_text(encoding="utf-8")
        size=int(re.search(r"^SEED_SIZE\s*=\s*(\d+)",pin_source,re.M).group(1))
        sha=re.search(r'^SEED_SHA256\s*=\s*"([0-9a-f]{64})"',pin_source,re.M).group(1)
        raw=base64.b64decode("".join(SEED_B64.read_text(encoding="ascii").split()),validate=True)
    except Exception as exc:
        return {"ok":False,"error":f"{type(exc).__name__}: {exc}"}
    digest=hashlib.sha256(raw).hexdigest()
    header_ok=(len(raw)>160
               and "MetaQuotes Ltd." in raw[4:80].decode("utf-16le","ignore")
               and raw[132:146].decode("utf-16le","ignore")=="Servers")
    ok=len(raw)==size and digest==sha and header_ok
    return {"ok":ok,"size":len(raw),"pinned_size":size,
            "sha256_prefix":digest[:12],"pinned_sha256_prefix":sha[:12],
            "genuine_header":header_ok,
            "error":"" if ok else "seed size/SHA-256/header does not match its pin"}

def probe(host,port,timeout):
    """Resolve a host and attempt TCP to the exact provider-documented port."""
    try:
        rows=socket.getaddrinfo(host,port,type=socket.SOCK_STREAM)
        addresses=sorted({row[4][0] for row in rows})
    except OSError as exc:
        return {"host":host,"port":port,"dns":"NO","tcp":"NOT_TESTED","addresses":[],
                "dns_error":f"{type(exc).__name__}: {exc}",
                "tcp_error":"not attempted because DNS resolution failed"}
    if not addresses:
        return {"host":host,"port":port,"dns":"NO","tcp":"NOT_TESTED","addresses":[],
                "dns_error":"getaddrinfo returned no addresses",
                "tcp_error":"not attempted because DNS returned no addresses"}
    failures=[]
    for address in addresses:
        family=socket.AF_INET6 if ":" in address else socket.AF_INET
        destination=(address,port,0,0) if family==socket.AF_INET6 else (address,port)
        try:
            with socket.socket(family,socket.SOCK_STREAM) as sock:
                sock.settimeout(timeout)
                sock.connect(destination)
            return {"host":host,"port":port,"dns":"YES","tcp":"YES","addresses":addresses,"dns_error":"","tcp_error":""}
        except OSError as exc:
            failures.append(f"{address}:{port}: {type(exc).__name__}: {exc}")
    return {"host":host,"port":port,"dns":"YES","tcp":"NO","addresses":addresses,"dns_error":"","tcp_error":"; ".join(failures)}

def probe_mode(entry,timeout,catalogue_pass=False):
    endpoints=entry.get("network_endpoints",[])
    if not endpoints:
        # No provider-published host:port exists for a server label, so
        # DNS/TCP is not applicable -- the catalogue exact-match + seed
        # integrity evidence is the required check. Fail closed: PASS
        # only when that evidence was actually verified by the caller.
        return {
            "server_names":entry["server_names"],
            "dns":"N/A (label)","tcp":"N/A (label)",
            "port_tested":None,"probes":[],
            "result":CATALOGUE_PASS if catalogue_pass else "FAIL",
            "note":entry.get("network_note","Exact server catalogue is in the app."),
        }
    results=[]
    for endpoint in endpoints:
        result=probe(endpoint["host"],endpoint["port"],timeout)
        result["server_label"]=endpoint["server_label"]
        results.append(result)
    passed=all(x["dns"]=="YES" and x["tcp"]=="YES" for x in results)
    return {
        "server_names":entry["server_names"],
        "dns":"YES" if all(x["dns"]=="YES" for x in results) else "NO",
        "tcp":"YES" if all(x["tcp"]=="YES" for x in results) else "NO",
        "port_tested":", ".join(str(x["port"]) for x in results),
        "probes":results,"result":"PASS" if passed else "FAIL",
        "note":entry.get("network_note",""),
    }

def render(report):
    lines=[
        "# DestinedFX broker endpoint validation (read-only)","",
        f"- UTC: {report['timestamp_utc']}",f"- Commit: {report['commit']}",
        "- Scope: exactly five MT5 broker profiles configured in this repository",
        "- Account credentials used: NONE","- Orders/trades sent: NONE",
        "- Test: catalogue exact-match (config vs Mt5ServerCatalog.kt) + bundled terminal catalogue seed integrity for every broker/mode; DNS plus TCP only where the provider publishes a host:port (HFM)",
        f"- Bundled merged terminal catalogue seed: {'PASS' if report.get('catalogue_seed',{}).get('ok') else 'FAIL'} (size {report.get('catalogue_seed',{}).get('size')} bytes, SHA-256 {report.get('catalogue_seed',{}).get('sha256_prefix')}..., genuine MetaQuotes header; bridge auto-installs it before sign-in, no owner file/env step)",
        "- Authenticated MT5 handshake/version: NOT PROVEN until the owner logs in with DEMO","",
        "| Broker | Mode | Server label | Port tested | DNS | TCP | Result |",
        "|---|---|---|---:|---|---|---|"
    ]
    safe=lambda value: str(value).replace("|",r"\|").replace("\n"," ")
    for broker in report["brokers"]:
        for mode_name,mode in (("DEMO",broker["demo"]),("REAL",broker["real"])):
            label=", ".join(mode["server_names"])
            port=mode["port_tested"] or "—"
            lines.append(f"| {safe(broker['name'])} | {mode_name} | {safe(label)} | {port} | {mode['dns']} | {mode['tcp']} | {safe(mode['result'])} |")
    lines.extend(["","## Exact endpoint diagnostics",""])
    for broker in report["brokers"]:
        for mode_name,mode in (("DEMO",broker["demo"]),("REAL",broker["real"])):
            lines.append(f"### {broker['name']} — {mode_name}")
            if not mode["probes"]:
                lines.append(f"- Catalogue validation: {mode['result']} ({len(mode['server_names'])} labels exact-match the app catalogue)")
                lines.append(f"- Why no DNS/TCP probe: {mode['note']}")
                if broker.get("endpoint_research"):
                    lines.append(f"- Endpoint research: {broker['endpoint_research']}")
                for url in broker.get("source_urls",[]):
                    lines.append(f"- Provider source: {url}")
            for item in mode["probes"]:
                lines.append(f"- {item['server_label']} at {item['host']}:{item['port']}: DNS {item['dns']}; TCP {item['tcp']}")
                if item["dns_error"]: lines.append(f"  - Exact DNS error: {item['dns_error']}")
                if item["tcp_error"]: lines.append(f"  - Exact TCP result: {item['tcp_error']}")
            if mode["note"] and mode["probes"]: lines.append(f"- Config note: {mode['note']}")
            lines.append("")
    lines.extend([
        "## Interpretation",
        f"- {CATALOGUE_PASS}: every label above was exact-matched against Mt5ServerCatalog.kt and the bundled merged terminal catalogue seed verified against its pin; the exact server catalogue ships in the app dropdown/search (typed exact server also accepted) and the bridge installs the terminal catalogue automatically; no owner file/env hunt and no owner server needed. Those providers publish account-specific server labels (found in the Personal Area / MT5 broker search), not a reusable DNS host:port, so a DNS/TCP probe of the label would be fake validation.",
        "- HFM Demo uses port 1950 and HFM Live1 uses port 1951 on the configured Europe1 cluster host.",
        "- TCP success proves only that a socket accepted a connection on the tested port.",
        "- DNS/TCP checks do not authenticate an account, verify terminal version, or prove the account's actual DEMO/REAL mode.",
        "- No MT5 handshake, account login, or trading was attempted.",
    ])
    return "\n".join(lines)+"\n"

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config",type=Path,default=CONFIG)
    parser.add_argument("--timeout",type=float,default=5.0)
    parser.add_argument("--strict-network",action="store_true")
    parser.add_argument("--json-out",type=Path)
    parser.add_argument("--markdown-out",type=Path)
    parser.add_argument("--commit",default=os.environ.get("GITHUB_SHA","working-tree"))
    args=parser.parse_args()
    if not 0.2<=args.timeout<=15: parser.error("timeout must be between 0.2 and 15 seconds")
    data=json.loads(args.config.read_text(encoding="utf-8"))
    if data.get("schema_version")!=2 or not isinstance(data.get("brokers"),list):
        raise SystemExit("Invalid broker validation config")
    errors=validate_catalog(data)
    if errors:
        for error in errors: print(f"CONFIG FAIL: {error}",file=sys.stderr)
        return 2
    # Catalogue evidence gate: config labels already exact-matched the
    # app catalogue above; the bundled terminal catalogue seed must
    # also verify, or every catalogue-only profile FAILs (no PASS
    # theatre, nothing silently skipped).
    seed=verify_catalogue_seed()
    by_id={item["spec_id"]:item for item in data["brokers"]}
    results=[]
    failures=[]
    if not seed["ok"]:
        failures.append(f"bundled terminal catalogue seed failed verification: {seed.get('error')}")
    for spec_id in ORDER:
        broker=by_id[spec_id]
        demo=probe_mode(broker["demo"],args.timeout,catalogue_pass=seed["ok"])
        real=probe_mode(broker["real"],args.timeout,catalogue_pass=seed["ok"])
        for mode_name,mode in (("DEMO",demo),("REAL",real)):
            if mode["result"]=="FAIL":
                failures.append(f"{LABELS[spec_id]} {mode_name}: validation failed")
        results.append({"spec_id":spec_id,"name":LABELS[spec_id],
                        "source_urls":broker.get("source_urls",[]),
                        "endpoint_research":broker.get("endpoint_research",""),
                        "demo":demo,"real":real})
    report={
        "schema_version":2,"timestamp_utc":datetime.now(timezone.utc).isoformat(),
        "commit":args.commit,"brokers":results,"network_failures":failures,
        "catalogue_seed":seed,
        "credentials_used":False,"orders_sent":False,"mt5_authenticated_handshake":"NOT_PROVEN",
    }
    markdown=render(report)
    print(markdown,end="")
    if args.json_out:
        args.json_out.parent.mkdir(parents=True,exist_ok=True)
        args.json_out.write_text(json.dumps(report,indent=2)+"\n",encoding="utf-8")
    if args.markdown_out:
        args.markdown_out.parent.mkdir(parents=True,exist_ok=True)
        args.markdown_out.write_text(markdown,encoding="utf-8")
    summary=os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary,"a",encoding="utf-8") as stream: stream.write(markdown)
    # Catalogue/seed failures always gate; configured-endpoint DNS/TCP
    # failures gate under --strict-network (CI). Nothing is skipped:
    # every broker/mode above carries PASS or FAIL.
    if failures and (args.strict_network or not seed["ok"]):
        print("VALIDATION FAIL: "+"; ".join(failures),file=sys.stderr)
        return 1
    return 0

if __name__=="__main__": raise SystemExit(main())
