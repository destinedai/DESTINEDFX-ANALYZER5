import ast
from pathlib import Path


def test_every_local_app_import_is_copied_into_the_bridge_image():
    bridge = Path(__file__).parent
    tree = ast.parse((bridge / "app.py").read_text())
    local_imports = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            names = [alias.name for alias in node.names]
        elif isinstance(node, ast.ImportFrom) and node.module:
            names = [node.module.split(".")[0]]
        else:
            continue
        for name in names:
            if (bridge / f"{name}.py").exists():
                local_imports.add(name)

    dockerfile = (bridge / "Dockerfile").read_text()
    copied = {
        Path(token).stem
        for line in dockerfile.splitlines()
        if line.startswith("COPY ")
        for token in line[5:].split()
        if token.endswith(".py")
    }

    assert not (local_imports - copied), (
        "bridge/Dockerfile must COPY every local module imported by app.py; "
        f"missing: {sorted(local_imports - copied)}"
    )
