from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def test_ci_debug_signer_is_explicit_and_default_developer_signing_is_preserved():
    build = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    workflow = (ROOT / ".github" / "workflows" / "build-apk.yml").read_text(encoding="utf-8")
    assert 'System.getenv("DESTINEDFX_DEBUG_KEYSTORE_PATH")' in build
    assert 'create("destinedfxCiDebug")' in build
    assert 'storeFile = file(destinedFxDebugKeystorePath)' in build
    assert 'signingConfig = signingConfigs.getByName("destinedfxCiDebug")' in build
    assert 'if (destinedFxDebugKeystorePath.isNotBlank())' in build
    assert 'DESTINEDFX_DEBUG_KEYSTORE_PATH=$GITHUB_WORKSPACE/debug.keystore' in workflow
    assert 'keyAlias = "androiddebugkey"' in build

 
def test_production_release_requires_owner_upload_key_endpoints_and_emulator_acceptance():
    build = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    workflow = (ROOT / ".github" / "workflows" / "build-apk.yml").read_text(encoding="utf-8")
    ui = (ROOT / "app" / "src" / "main" / "java" / "com" / "example" / "ui" / "SimplifiedBotWorkstation.kt").read_text(encoding="utf-8")
    trading_ui = (ROOT / "app" / "src" / "main" / "java" / "com" / "example" / "ui" / "bot" / "BotTradingDashboard.kt").read_text(encoding="utf-8")
    preview_ui = (ROOT / "app" / "src" / "main" / "java" / "com" / "example" / "ui" / "workstations" / "BotWorkstation.kt").read_text(encoding="utf-8")
    assert "KEYSTORE_PATH" in build and "STORE_PASSWORD" in build and "KEY_PASSWORD" in build
    assert "destinedFxEmulatorAccepted" in build
    assert r'APK_BUILD_LABEL", "\"RELEASE APK - DEMO DEFAULT - REAL MT5 AVAILABLE AFTER CONFIRMATION\""' in build
    assert "android-release-apk:" in workflow
    assert "DESTINEDFX_UPLOAD_KEYSTORE_B64" in workflow
    assert "assembleRelease" in workflow
    assert "live_emulator_accepted" in workflow
    for label in (
        "MT5 VERIFIED",
        "REAL MT5 selected. Log in to the REAL account, then press CONFIRM REAL TRADE.",
        "HELP · HOW TO TRADE",
    ):
        assert label in ui or label in trading_ui
    assert "selectMt5Slot" in ui
    assert 'if (mode == "LIVE" && !storedDemoPass && !canSelectMt5Mode' not in ui
    assert "liveLoginHostProfile" not in ui
    assert "onShowTradeHelp = { showTradeHelp = true }" in ui
    assert "onShowTradeHelp: () -> Unit" in trading_ui
    assert "onClick = onShowTradeHelp" in trading_ui
    assert "refreshManagedHostReadiness" in ui
    assert "CONFIRM REAL TRADE" in ui
    assert "liveDemoPassAccepted && snapshot?.liveAuthorized != true" not in ui
    assert "authorizeLiveSession" in (ROOT / "app" / "src" / "main" / "java" / "com" / "example" / "data" / "trade" / "MT5RemoteBridgeClient.kt").read_text(encoding="utf-8")
    assert '"Emulator" to com.example.BuildConfig.DESTINEDFX_EMULATOR_ACCEPTED' not in preview_ui


def test_no_tracked_credential_files_and_gitignore_covers_secret_material():
    """Public repo: credential files must stay untracked and gitignored."""
    import re
    import subprocess

    gitignore = (ROOT / ".gitignore").read_text(encoding="utf-8")
    for pattern in (".env.*", "!.env.example", "*.p12", "*.pfx", "*.pem",
                    "*.key", "key.properties", "accounts.dat", "*.jks",
                    "*.keystore"):
        assert pattern in gitignore, f".gitignore missing {pattern}"
    if not (ROOT / ".git").exists():
        return
    tracked = subprocess.run(
        ["git", "-C", str(ROOT), "ls-files"],
        capture_output=True, text=True, check=True,
    ).stdout.splitlines()
    forbidden = re.compile(
        r"(^|/)(\.env($|\.(?!example$))|.*\.(jks|keystore|p12|pfx|pem|key)$"
        r"|accounts\.dat|key\.properties|id_rsa.*|id_ed25519.*)$"
    )
    offenders = [f for f in tracked if forbidden.search(f)]
    assert not offenders, f"tracked credential files: {offenders}"
