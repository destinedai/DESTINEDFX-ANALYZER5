import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / "scripts/lightning/fix_mcp_bind.py"

SOURCE = """#property strict
#include <Trade\\Trade.mqh>
int OnInit()
{
   int s=SocketCreate();
   if(!SocketBind(s,"127.0.0.1",22346)) { Print("MCP bind error"); return INIT_FAILED; }
   return INIT_SUCCEEDED;
}
void OnTick() {}
void OnTimer() {}
void OnDeinit(const int reason) {}
"""


def run(prefix: Path) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT), "--apply"],
        cwd=ROOT,
        env={**os.environ, "WINEPREFIX": str(prefix)},
        text=True,
        capture_output=True,
        check=False,
    )


def test_patcher_adds_single_instance_guard_once(tmp_path: Path) -> None:
    prefix = tmp_path / "wine"
    experts = prefix / "drive_c/Program-FBS/MQL5/Experts"
    charts = prefix / "drive_c/Program-FBS/MQL5/Profiles/Charts/Default"
    experts.mkdir(parents=True)
    charts.mkdir(parents=True)
    source = experts / "MCP_Server.mq5"
    source.write_text(SOURCE, encoding="utf-8")
    (charts / "chart01.chr").write_text("name=MCP_Server\n", encoding="utf-8")

    first = run(prefix)
    assert first.returncode == 0, first.stdout + first.stderr
    text = source.read_text(encoding="utf-8")
    assert "#include <MCPBindGuard.mqh>" in text
    assert text.count("MCPBindGuardAcquire(22346)") == 1
    assert text.count("MCPBindGuardIsOwner()") == 2
    assert text.count("MCPBindGuardRelease(22346)") == 1
    assert (prefix / "drive_c/Program-FBS/MQL5/Include/MCPBindGuard.mqh").is_file()
    assert "MCP source files: 1" in first.stdout
    assert "Charts mentioning MCP: 1" in first.stdout

    second = run(prefix)
    assert second.returncode == 0
    assert "OnInit: already present" in second.stdout
    assert len(list(experts.glob("*.bak.*"))) == 1


def test_no_source_tells_owner_to_keep_one_chart(tmp_path: Path) -> None:
    prefix = tmp_path / "wine"
    (prefix / "drive_c/Program-FBS/MQL5/Experts").mkdir(parents=True)
    result = run(prefix)
    assert result.returncode == 2
    assert "Keep MCP on exactly ONE chart" in result.stdout
