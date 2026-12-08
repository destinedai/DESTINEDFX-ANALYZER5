"""The Linux installer and Docker image copy Bridge modules by name; a missing one only fails on a real host."""
import ast
import re
from pathlib import Path

BRIDGE = Path(__file__).resolve().parent
ROOT = BRIDGE.parent
INSTALLER = (ROOT / "scripts/linux-host/install-self-hosted.sh").read_text()
LOCAL = {p.stem for p in BRIDGE.glob("*.py")}


def closure(entry_points, shipped):
    missing, queue, seen = set(), list(entry_points), set()
    while queue:
        name = queue.pop()
        if name in seen:
            continue
        seen.add(name)
        if name not in shipped:
            missing.add(name)
        for node in ast.walk(ast.parse((BRIDGE / f"{name}.py").read_text())):
            names = [a.name for a in node.names] if isinstance(node, ast.Import) else (
                [node.module] if isinstance(node, ast.ImportFrom) and node.module else [])
            queue += [n for n in names if n in LOCAL]
    return missing


def test_linux_installer_ships_every_module_the_bridge_imports():
    listed = re.search(r"(?m)^for rel in (app\.py [^;]+); do", INSTALLER).group(1).split()
    shipped = {name.removesuffix(".py") for name in listed}
    assert closure(["app", "owner_ctl", "enrol_host"], shipped) == set()


def test_owner_docker_image_ships_every_module_the_bridge_imports():
    dockerfile = (BRIDGE / "Dockerfile").read_text()
    shipped = {m for line in dockerfile.splitlines() if line.startswith("COPY ")
               for m in re.findall(r"(\w+)\.py", line)}
    assert closure(["asgi", "enrol_host"], shipped) == set()
