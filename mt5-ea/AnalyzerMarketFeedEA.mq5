#property strict
#property version   "1.00"
#property description "DestinedFX independent read-only MT5 market feed for Analyzer"

input string InpAnalyzerFeedBaseURL = "http://127.0.0.1:8000";
input string InpFeedFileName = "destinedfx_analyzer_feed.json";
input int    InpPublishSeconds = 2;
input int    InpMaxMarketWatchSymbols = 64;
input int    InpBarsPerTimeframe = 80;

string g_selectedSymbol = "";
string g_selectedTimeframe = "M15";
bool g_busy = false;

string JsonEscape(const string value)
{
   string out = "";
   for(int i = 0; i < StringLen(value); i++)
   {
      ushort ch = StringGetCharacter(value, i);
      if(ch == 34) out += "\\\"";
      else if(ch == 92) out += "\\\\";
      else if(ch >= 32) out += StringSubstr(value, i, 1);
   }
   return out;
}

bool IsAllowedLocalFeedUrl(string value)
{
   if(StringLen(value) > 0 && StringGetCharacter(value, StringLen(value) - 1) == 47)
      value = StringSubstr(value, 0, StringLen(value) - 1);
   return value == "http://127.0.0.1:8000" || value == "http://localhost:8000" ||
          value == "http://172.30.250.3:8000";
}

bool HttpRequest(const string method, const string path, const string payload, string &response)
{
   string headers = "Accept: application/json\r\n";
   char data[];
   if(method == "POST")
   {
      headers += "Content-Type: application/json\r\n";
      int copied = StringToCharArray(payload, data, 0, WHOLE_ARRAY, CP_UTF8);
      if(copied > 0) ArrayResize(data, copied - 1);
   }
   else
   {
      ArrayResize(data, 0);
   }

   char result[];
   string resultHeaders;
   ResetLastError();
   int status = WebRequest(method, InpAnalyzerFeedBaseURL + path, headers, 2500,
                           data, result, resultHeaders);
   if(status < 200 || status >= 300)
   {
      response = "";
      return false;
   }
   response = CharArrayToString(result, 0, -1, CP_UTF8);
   return true;
}

bool ReadJsonString(const string json, const string key, string &value)
{
   string needle = "\"" + key + "\"";
   int at = StringFind(json, needle);
   if(at < 0) return false;
   at = StringFind(json, ":", at + StringLen(needle));
   if(at < 0) return false;
   at++;
   while(at < StringLen(json))
   {
      ushort ch = StringGetCharacter(json, at);
      if(ch != 32 && ch != 9 && ch != 10 && ch != 13) break;
      at++;
   }
   if(at >= StringLen(json) || StringGetCharacter(json, at) != 34) return false;
   at++;
   value = "";
   bool escaped = false;
   for(int i = at; i < StringLen(json); i++)
   {
      ushort ch = StringGetCharacter(json, i);
      if(escaped)
      {
         if(ch == 34 || ch == 92 || ch == 47) value += StringSubstr(json, i, 1);
         else if(ch == 110) value += "\n";
         else if(ch == 114) value += "\r";
         else if(ch == 116) value += "\t";
         escaped = false;
         continue;
      }
      if(ch == 92) { escaped = true; continue; }
      if(ch == 34) return true;
      if(ch >= 32) value += StringSubstr(json, i, 1);
   }
   return false;
}

string ChartTimeframeLabel()
{
   ENUM_TIMEFRAMES tf = (ENUM_TIMEFRAMES)ChartPeriod(0);
   switch(tf)
   {
      case PERIOD_M1: return "M1";
      case PERIOD_M5: return "M5";
      case PERIOD_M15: return "M15";
      case PERIOD_M30: return "M30";
      case PERIOD_H1: return "H1";
      case PERIOD_H4: return "H4";
      case PERIOD_D1: return "D1";
      case PERIOD_W1: return "W1";
   }
   return "M15";
}

ENUM_TIMEFRAMES ParseTimeframe(const string label)
{
   if(label == "M1") return PERIOD_M1;
   if(label == "M5") return PERIOD_M5;
   if(label == "M15") return PERIOD_M15;
   if(label == "M30") return PERIOD_M30;
   if(label == "H1") return PERIOD_H1;
   if(label == "H4") return PERIOD_H4;
   if(label == "D1") return PERIOD_D1;
   if(label == "W1") return PERIOD_W1;
   return PERIOD_CURRENT;
}

void PollAnalyzerSelection()
{
   string response = "";
   if(!HttpRequest("GET", "/v1/analyzer/market-selection", "", response)) return;

   string symbol = "";
   string timeframe = "";
   if(ReadJsonString(response, "symbol", symbol) && symbol != "")
   {
      if(SymbolSelect(symbol, true))
         g_selectedSymbol = symbol;
   }
   if(ReadJsonString(response, "timeframe", timeframe))
   {
      if(ParseTimeframe(timeframe) != PERIOD_CURRENT)
         g_selectedTimeframe = timeframe;
   }
   if(g_selectedSymbol == "")
   {
      string current = ChartSymbol(0);
      if(current != "" && SymbolSelect(current, true))
         g_selectedSymbol = current;
   }
}

bool IsFeedSafeSymbol(const string symbol)
{
   int length = StringLen(symbol);
   if(length < 1 || length > 32) return false;
   for(int i = 0; i < length; i++)
   {
      ushort ch = StringGetCharacter(symbol, i);
      bool allowed = (ch >= 48 && ch <= 57) || (ch >= 65 && ch <= 90) ||
                     (ch >= 97 && ch <= 122) || ch == 46 || ch == 95 ||
                     ch == 35 || ch == 32 || ch == 45;
      if(!allowed) return false;
   }
   return true;
}

void AddSymbol(const string inputSymbol, string &symbols[], int &count, const int limit)
{
   string symbol = inputSymbol;
   StringTrimLeft(symbol);
   StringTrimRight(symbol);
   if(symbol == "" || count >= limit || !IsFeedSafeSymbol(symbol)) return;
   for(int i = 0; i < count; i++)
      if(StringCompare(symbols[i], symbol, false) == 0) return;
   if(!SymbolSelect(symbol, true)) return;
   ArrayResize(symbols, count + 1);
   symbols[count] = symbol;
   count++;
}

int BuildSymbolList(string &symbols[])
{
   int count = 0;
   int limit = (int)MathMax(1, MathMin(128, InpMaxMarketWatchSymbols));
   ArrayResize(symbols, 0);
   AddSymbol(g_selectedSymbol, symbols, count, limit);
   int total = SymbolsTotal(true);
   for(int i = 0; i < total && count < limit; i++)
      AddSymbol(SymbolName(i, true), symbols, count, limit);
   return count;
}

string BuildSymbolsJson(const string &symbols[], const int count)
{
   string out = "[";
   for(int i = 0; i < count; i++)
   {
      if(i > 0) out += ",";
      out += "\"" + JsonEscape(symbols[i]) + "\"";
   }
   return out + "]";
}

string BuildQuotesJson(const string &symbols[], const int count, const bool terminalConnected)
{
   string out = "[";
   int emitted = 0;
   if(!terminalConnected) return out + "]";
   datetime utcNow = TimeGMT();
   datetime serverNow = TimeTradeServer();
   long serverUtcOffsetMs = (long)(serverNow - utcNow) * 1000;
   for(int i = 0; i < count; i++)
   {
      string symbol = symbols[i];
      MqlTick tick;
      if(!SymbolInfoTick(symbol, tick)) continue;
      long stamp = (long)tick.time_msc - serverUtcOffsetMs;
      int digits = (int)SymbolInfoInteger(symbol, SYMBOL_DIGITS);
      if(stamp <= 0 || digits < 0 || digits > 12 ||
         !MathIsValidNumber(tick.bid) || !MathIsValidNumber(tick.ask) ||
         tick.bid <= 0 || tick.ask < tick.bid) continue;
      if(emitted > 0) out += ",";
      out += StringFormat("{\"symbol\":\"%s\",\"bid\":%.15f,\"ask\":%.15f,\"digits\":%d,\"timestamp_ms\":%I64d}",
                          JsonEscape(symbol), tick.bid, tick.ask, digits, stamp);
      emitted++;
   }
   return out + "]";
}

string BuildCandlesJson(const string &symbols[], const int count, const bool terminalConnected)
{
   string out = "[";
   if(!terminalConnected || count < 1)
      return out + "]";

   ENUM_TIMEFRAMES timeframes[8] =
   {
      PERIOD_M1, PERIOD_M5, PERIOD_M15, PERIOD_M30,
      PERIOD_H1, PERIOD_H4, PERIOD_D1, PERIOD_W1
   };
   string labels[8] = {"M1","M5","M15","M30","H1","H4","D1","W1"};
   datetime utcNow = TimeGMT();
   datetime serverNow = TimeTradeServer();
   long serverUtcOffsetSeconds = (long)(serverNow - utcNow);
   int requested = (int)MathMax(20, MathMin(120, InpBarsPerTimeframe));
   // The Bridge accepts at most 8000 candles. Every Market Watch symbol gets
   // all 8 timeframes; the selected symbol keeps the full bar count and the
   // rest share the remaining budget so no symbol is left with an empty array.
   int budget = 7200;
   int perExtra = (int)MathMax(1, MathMin(requested, budget / (count * 8)));
   int emitted = 0;
   // CopyRates is the expensive call on Wine. Quotes cover the whole watch
   // list, but candles are built for the selected symbol plus the first few
   // pairs so the feed is not stuck for minutes before its first write.
   int candleSymbols = (int)MathMin(count, 8);

   for(int si = 0; si < candleSymbols; si++)
   {
      string sym = symbols[si];
      int barsForSymbol = (StringCompare(sym, g_selectedSymbol, false) == 0) ? requested : perExtra;
      for(int ti = 0; ti < 8; ti++)
      {
         MqlRates rates[];
         ArraySetAsSeries(rates, true);
         int got = CopyRates(sym, timeframes[ti], 1, barsForSymbol, rates);
         if(got < 1) continue;
         for(int ri = got - 1; ri >= 0; ri--)
         {
            if(emitted >= budget) break;
            MqlRates bar = rates[ri];
            long stamp = ((long)bar.time - serverUtcOffsetSeconds) * 1000;
            double o = bar.open, h = bar.high, l = bar.low, c = bar.close;
            double volume = (double)bar.tick_volume;
            if(stamp <= 0 || stamp > (long)utcNow * 1000 ||
               !MathIsValidNumber(o) || !MathIsValidNumber(h) ||
               !MathIsValidNumber(l) || !MathIsValidNumber(c) ||
               !MathIsValidNumber(volume) || o <= 0 || h < MathMax(o, c) ||
               l > MathMin(o, c) || h < l || volume < 0) continue;
            if(emitted > 0) out += ",";
            out += StringFormat("{\"symbol\":\"%s\",\"timeframe\":\"%s\",\"timestamp_ms\":%I64d,\"open\":%.15f,\"high\":%.15f,\"low\":%.15f,\"close\":%.15f,\"volume\":%.0f,\"complete\":true}",
                                JsonEscape(sym), labels[ti], stamp,
                                o, h, l, c, volume);
            emitted++;
         }
         if(emitted >= budget) break;
      }
      if(emitted >= budget) break;
   }
   return out + "]";
}

string AnalyzerAccountMode()
{
   long mode = AccountInfoInteger(ACCOUNT_TRADE_MODE);
   if(mode == ACCOUNT_TRADE_MODE_DEMO) return "DEMO";
   if(mode == ACCOUNT_TRADE_MODE_REAL) return "LIVE";
   return "";
}

bool WriteAnalyzerFeedFile(const string payload)
{
   // Local fallback for terminals where WebRequest is blocked. The Bridge reads
   // this file from the terminal's MQL5\Files folder.
   char bytes[];
   int copied = StringToCharArray(payload, bytes, 0, WHOLE_ARRAY, CP_UTF8);
   if(copied <= 0) return false;
   ArrayResize(bytes, copied - 1);
   int handle = FileOpen(InpFeedFileName, FILE_WRITE|FILE_BIN);
   if(handle == INVALID_HANDLE)
   {
      PrintFormat("Analyzer feed file open failed: %s error=%d", InpFeedFileName, GetLastError());
      return false;
   }
   FileWriteArray(handle, bytes, 0, ArraySize(bytes));
   FileClose(handle);
   return true;
}

bool AnalyzerSessionReady(string &accountLogin, string &accountServer, string &accountMode)
{
   long login = (long)AccountInfoInteger(ACCOUNT_LOGIN);
   string server = AccountInfoString(ACCOUNT_SERVER);
   bool terminalFlag = (TerminalInfoInteger(TERMINAL_CONNECTED) != 0);
   accountLogin = login > 0 ? StringFormat("%I64d", login) : "";
   accountServer = server;
   accountMode = AnalyzerAccountMode();
   // A logged-in terminal can briefly report TERMINAL_CONNECTED=false while the
   // trade-server socket reconnects. The account identity is still real, so use
   // it as the fallback instead of publishing an empty feed forever.
   bool ready = login > 0 && server != "";
   static long lastLogin = -1;
   static bool lastReady = false;
   static bool lastFlag = false;
   if(ready != lastReady || login != lastLogin || terminalFlag != lastFlag)
   {
      PrintFormat("Analyzer session: ready=%s terminal_flag=%s login=%I64d server=%s mode=%s",
                  ready ? "true" : "false", terminalFlag ? "true" : "false",
                  login, server, accountMode);
      lastReady = ready;
      lastLogin = login;
      lastFlag = terminalFlag;
   }
   return ready;
}

void PublishAnalyzerMarketData()
{
   string accountLogin = "";
   string accountServer = "";
   string accountMode = "";
   bool terminalConnected = AnalyzerSessionReady(accountLogin, accountServer, accountMode);
   string symbols[];
   int count = BuildSymbolList(symbols);
   string payload = StringFormat(
      "{\"terminal_connected\":%s,\"account_login\":\"%s\",\"account_server\":\"%s\",\"account_mode\":\"%s\",\"symbols\":%s,\"broker_quotes\":%s,\"broker_candles\":%s}",
      terminalConnected ? "true" : "false",
      JsonEscape(accountLogin), JsonEscape(accountServer), JsonEscape(accountMode),
      BuildSymbolsJson(symbols, count),
      BuildQuotesJson(symbols, count, terminalConnected),
      BuildCandlesJson(symbols, count, terminalConnected)
   );
   bool wroteFile = WriteAnalyzerFeedFile(payload);
   string response = "";
   bool posted = HttpRequest("POST", "/v1/analyzer/market-heartbeat", payload, response);
   static datetime lastLog = 0;
   if(TimeLocal() - lastLog >= 30)
   {
      PrintFormat("Analyzer feed publish: connected=%s login=%s server=%s mode=%s symbols=%d file=%s http=%s bytes=%d",
                  terminalConnected ? "true" : "false", accountLogin, accountServer, accountMode,
                  count, wroteFile ? "ok" : "fail", posted ? "ok" : "fail", StringLen(payload));
      lastLog = TimeLocal();
   }
}

int OnInit()
{
   Print("Analyzer OnInit entered");
   if(!IsAllowedLocalFeedUrl(InpAnalyzerFeedBaseURL))
   {
      Print("Analyzer feed requires the local read-only Bridge URL: 127.0.0.1:8000 or the owner Docker bridge 172.30.250.3:8000");
      return INIT_PARAMETERS_INCORRECT;
   }
   if(InpPublishSeconds < 1 || InpPublishSeconds > 10 ||
      InpMaxMarketWatchSymbols < 1 || InpBarsPerTimeframe < 60)
      return INIT_PARAMETERS_INCORRECT;
   g_selectedSymbol = ChartSymbol(0);
   g_selectedTimeframe = ChartTimeframeLabel();
   int publishSeconds = (int)MathMax(2, MathMin(5, InpPublishSeconds));
   EventSetTimer(publishSeconds);
   PrintFormat("DestinedFX Analyzer market feed initialized; timer=%ds symbol=%s tf=%s terminal_flag=%s auto_trading=%s login=%I64d server=%s",
               publishSeconds, g_selectedSymbol, g_selectedTimeframe,
               TerminalInfoInteger(TERMINAL_CONNECTED) ? "true" : "false",
               TerminalInfoInteger(TERMINAL_TRADE_ALLOWED) ? "true" : "false",
               (long)AccountInfoInteger(ACCOUNT_LOGIN), AccountInfoString(ACCOUNT_SERVER));
   // Publish once immediately after the init line is in the log. If the chart
   // has no ticks and Wine throttles the timer, this still writes the account
   // identity and a first market snapshot.
   PublishIfDue();
   return INIT_SUCCEEDED;
}

void OnDeinit(const int reason)
{
   EventKillTimer();
}

void PublishIfDue()
{
   static datetime lastPublish = 0;
   int dueSeconds = (int)MathMax(2, MathMin(5, InpPublishSeconds));
   if(g_busy || TimeLocal() - lastPublish < dueSeconds) return;
   lastPublish = TimeLocal();
   g_busy = true;
   PollAnalyzerSelection();
   PublishAnalyzerMarketData();
   g_busy = false;
}

void OnTimer()
{
   PublishIfDue();
}

void OnTick()
{
   // Redundant publisher for the case where the timer is throttled after load.
   // Read-only: deliberately no order or trade logic.
   PublishIfDue();
}
