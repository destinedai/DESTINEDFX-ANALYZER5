#property strict

// One MCP socket per terminal/account. Call Acquire() at the top of OnInit,
// IsOwner() at the top of OnTick/OnTimer, and Release() in OnDeinit.
bool g_mcp_bind_guard_owner = false;

string MCPBindGuardKey(const int port)
{
   return "DESTINEDFX_MCP_BIND_" + LongToString((long)AccountInfoInteger(ACCOUNT_LOGIN)) + "_" + IntegerToString(port);
}

bool MCPBindGuardAcquire(const int port = 22346)
{
   string key = MCPBindGuardKey(port);
   if(GlobalVariableCheck(key))
   {
      PrintFormat("MCP already running on 127.0.0.1:%d; skipping second bind", port);
      return false;
   }
   if(!GlobalVariableTemp(key))
   {
      PrintFormat("MCP singleton lock failed for 127.0.0.1:%d; refusing second bind", port);
      return false;
   }
   GlobalVariableSet(key, 1.0);
   g_mcp_bind_guard_owner = true;
   PrintFormat("MCP singleton lock acquired for 127.0.0.1:%d", port);
   return true;
}

bool MCPBindGuardIsOwner()
{
   return g_mcp_bind_guard_owner;
}

void MCPBindGuardRelease(const int port = 22346)
{
   if(!g_mcp_bind_guard_owner)
      return;
   GlobalVariableDel(MCPBindGuardKey(port));
   g_mcp_bind_guard_owner = false;
}
