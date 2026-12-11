import pathlib
p = pathlib.Path('.tmp-stab/patch_staging.py')
ls = p.read_text().splitlines(True)
start = None
for i, l in enumerate(ls):
    if l.strip().startswith('("""') and 'setup_wine_mt5.sh' in l and 'MT5 setup did not finish' in l:
        start = i
        break
assert start is not None, 'start not found'
end = start
while '""")' not in ls[end]:
    end += 1
old = '    "$ROOT/scripts/lightning/setup_wine_mt5.sh" || warn "MT5 setup did not finish; see .data/logs/mt5-install.log"'
new = "    ('" + old + "','    if [ \"${FORCE_SETUP:-0}\" != \"1\" ] && wine_prefix_ready \"$WINEPREFIX_PATH\" && ! wine_prefix_is_staging \"$WINEPREFIX_PATH\"; then\\n      warn \"Wine prefix is not wine-staging WoW64 (MT5 blank window). setup_wine_mt5.sh will rebuild it with staging.\"\\n    fi\\n'+'" + old + "'),\n"
ls[start:end + 1] = [new]
p.write_text(''.join(ls))
print('fixed lines', start, end)
