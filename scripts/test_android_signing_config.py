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
    assert 'keyAlias = System.getenv("KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "upload"' in build

 
def test_production_release_requires_owner_upload_key_emulator_and_service_origins():
    build = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    workflow = (ROOT / ".github" / "workflows" / "build-apk.yml").read_text(encoding="utf-8")
    ui = (ROOT / "app" / "src" / "main" / "java" / "com" / "example" / "ui" / "SimplifiedBotWorkstation.kt").read_text(encoding="utf-8")
    preview_ui = (ROOT / "app" / "src" / "main" / "java" / "com" / "example" / "ui" / "workstations" / "BotWorkstation.kt").read_text(encoding="utf-8")
    assert "KEYSTORE_PATH" in build and "STORE_PASSWORD" in build and "KEY_PASSWORD" in build
    assert "destinedFxEmulatorAccepted" in build
    assert "RELEASE APK - DEMO DEFAULT" in build
    assert "android-release-apk:" in workflow
    assert "DESTINEDFX_UPLOAD_KEYSTORE_B64" in workflow
    assert 'Entry type: PrivateKeyEntry' in workflow
    assert 'KEY_ALIAS=$KEY_ALIAS' in workflow
    assert '-storetype JKS' not in workflow
    assert "assembleRelease" in workflow
    assert "live_emulator_accepted" in workflow
    assert "-PdestinedfxCodespacesHostDiscovery=false" in workflow
    assert "-PdestinedfxCodespacesHostDiscovery=true" not in workflow
    assert 'if [[ -n "$MT5_MANAGED_SERVICE_URL" && -n "$MANAGEMENT_API_ORIGIN" ]]; then' not in workflow
    assert "require(mt5ManagedServiceUrl.isNotBlank())" in build
    assert "require(managementApiOrigin.isNotBlank())" in build
    assert "require(!destinedFxCodespacesHostDiscovery)" in build
    assert "MT5_MANAGED_SERVICE_URL: ${{ secrets.MT5_MANAGED_SERVICE_URL }}" in workflow
    assert "MANAGEMENT_API_ORIGIN: ${{ secrets.MANAGEMENT_API_ORIGIN }}" in workflow
    assert "--variant release" in workflow
    assert 'MT5_MANAGED_SERVICE_URL repository variable is missing' not in workflow
    assert 'MANAGEMENT_API_ORIGIN repository variable is missing' not in workflow
    assert "require(!destinedFxCodespacesHostDiscovery)" in build
    assert 'mt5ManagedServiceUrlBuildValue = mt5ManagedServiceUrl' in build
    assert 'grep -Fq \'MT5_MANAGED_SERVICE_URL =\' "$config"' in workflow
    assert 'grep -Fq \'MANAGEMENT_API_ORIGIN =\' "$config"' in workflow
    assert 'ignoreCase = true' in build
    for label in ('"Host Healthy"', '"Backup"', '"Broker Login"', '"RISK"'):
        assert label in ui
    assert "FilterChip(selected = selected, enabled = !busy, onClick = { selectMt5Slot(brand, mode) }" in ui
    assert 'if (mode == "LIVE" && !storedDemoPass && !canSelectMt5Mode' not in ui
    assert "hostProfile = liveLoginHostProfile" in ui
    assert "refreshManagedHostReadiness" in ui
    assert "liveDemoPassAccepted && snapshot?.liveAuthorized != true" in ui
    assert "authorizeLiveSession" in (ROOT / "app" / "src" / "main" / "java" / "com" / "example" / "data" / "trade" / "MT5RemoteBridgeClient.kt").read_text(encoding="utf-8")
    assert '"Emulator" to com.example.BuildConfig.DESTINEDFX_EMULATOR_ACCEPTED' not in preview_ui
