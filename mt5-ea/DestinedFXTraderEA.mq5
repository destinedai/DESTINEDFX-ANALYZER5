#property strict
#property version   "1.00"
#property description "DestinedFX MT5 v1 bridge EA; deterministic closed-candle managed strategies."
#include <Trade/Trade.mqh>
CTrade trade;

// The Bridge is the local adapter. The startup preset or destinedfx_ea.ini
// supplies the same URL, so the EA never depends on one hard-coded default.
string g_bridgeBaseURL="http://127.0.0.1:8000";
string g_expectedLogin="",g_expectedServer="",g_expectedAccountMode="",g_pairingCode="",g_broker="";
bool g_scanOnly=false;
input string InpCloudflareAccessClientId="";
input string InpCloudflareAccessClientSecret="";
input string InpStrategy="ict-silver-bullet";
input string InpPairingCode="";
input string InpExpectedLogin="";
input string InpExpectedServer="";
input string InpExpectedAccountMode="";
input string InpBroker="";
input string InpBridgeURL="http://127.0.0.1:8000";
input string InpConfigFile="destinedfx_ea.ini";
input bool InpFileBridge=true;
input string InpFileClaim="destinedfx_claim.json";
input string InpFileCommand="destinedfx_command.json";
input string InpSymbols="AUTO";
input string InpTimeframes="M5,M15,M30,H1,H4,D1";
input double InpRiskPercent=0.5; // locked max risk %/trade
input double InpMaxDailyLossPercent=1.0; // locked daily lock %
input int InpMaxConcurrentPositions=2;
input double InpInitialVolume=0.01;
input double InpMaxVolume=0.01;
input bool InpScalingEnabled=false;
input int InpScalingMinClosedTrades=20;
input int InpPollSeconds=2;
input int InpScanSeconds=10;
input int InpHeartbeatSeconds=5;
input int InpNewsFreshnessSeconds=120;
// Broker quote age is separate from calendar freshness. The default is intentionally conservative.
input int InpQuoteFreshnessSeconds=15;
input ulong InpMagic=5271026;
input int InpDeviationPoints=20;
input int InpSlippageAllowancePoints=20;
// Cost configuration is fail-closed: OBSERVED requires representative history;
// CONFIGURED_* requires positive operator-supplied costs and non-empty evidence.
input string InpCostModel="OBSERVED_ROUND_TURN";
input double InpCommissionPerLot=0.0;
input string InpCostEvidence="";
input double InpFallbackCommissionPerLot=7.0; // conservative round-turn cost allowance until observed history exists
// Trade management and signal quality (confluence now also reads
// momentum, volume, session and spread; each filter can be turned off).
input bool InpSessionFilterEnabled=false;
input int InpSessionStartHour=7;
input int InpSessionEndHour=21;
input int InpMaxSpreadPoints=0;
input bool InpUseTrailingStop=true;
input double InpTrailTriggerR=3.0; // Plan C trail >= +3R
input double InpTrailDistanceR=0.6;
input bool InpUseBreakeven=true;
input double InpBreakevenTriggerR=2.0; // Plan C +2R
input double InpBreakevenOffsetPoints=10;
input bool InpUsePartialClose=true;
input double InpPartialClosePercent=50.0;
input double InpPartialTriggerR=2.0; // Plan C: partial 50% at +2R + breakeven
input int InpTickScanSeconds=1;
input bool InpScanOnly=false;

// ===== A+ SETUP RANKING ENGINE config (single location) =====
// Universe: locked 17 symbols. H1 bias cached per closed H1 candle; M5
// trigger checks top-3 ranked symbols on closed M5 candles only.
#define APLUS_THRESHOLD 80.0
#define APLUS_RISK_PERCENT 0.5
#define APLUS_MAX_OPEN 1
#define APLUS_MAX_TRADES_DAY 3
#define APLUS_MAX_LOSSES_DAY 2
#define APLUS_DAILY_STOP_PERCENT 1.0 // locked (was 1.5)
#define APLUS_MIN_RR 2.0
#define APLUS_NEWS_BLACKOUT_SEC 900
#define APLUS_SPREAD_MAX_RATIO 1.5
#define APLUS_TOP_N 3
#define APLUS_W_HTF 25.0
#define APLUS_W_STRENGTH 20.0
#define APLUS_W_TRIGGER 25.0
#define APLUS_W_POI 15.0
#define APLUS_W_CONDITIONS 15.0
// Locked 17-symbol universe (metals/crypto/FX/indices). Canonical names
// only: the exact broker symbol (suffix/alias) is resolved from the
// logged-in terminal catalogue, never hardcoded per broker. NAS100 is an
// alias of US100, not an 18th symbol.
string APLUS_UNIVERSE[17]={"XAUUSD","XAGUSD","EURUSD","GBPUSD","USDJPY","USDCHF","AUDUSD","USDCAD","NZDUSD","EURGBP","EURJPY","GBPJPY","BTCUSD","ETHUSD","US30","US100","SPX500"};
int g_universeResolved=0,g_universeMissing=0; string g_universeDetail="";
string g_scanStatus="Waiting A+"; string g_scanReason="Scanning — no A+ setup";
string g_rankSym[3]={"","",""}; double g_rankScore[3]={0,0,0}; int g_rankBias[3]={0,0,0}; string g_rankWhy[3]={"","",""};
datetime g_rankCacheBar=0; int g_tradesToday=0; double g_dailyPnl=0;
string g_pauseReason="";
// ===== INSTITUTIONAL MARKET BRAIN config (Bot only; probability, never certainty) =====
#define BRAIN_TIER_B_MIN 70.0
#define BRAIN_TIER_B_RISK 0.25
#define BRAIN_FOCUS_SWITCH_POINTS 5.0
#define BRAIN_LOSS_BLOCK_SEC 3600
#define BRAIN_TIME_STOP_M5 12
string g_focusSym="",g_focusTier="WATCH",g_brainState="Scanning",g_brainInsight="Scanning — ranking all pairs for focus",g_brainRegime="",g_brainPattern="NONE",g_brainAmd="",g_brainTrigger="sweep + M5 CHoCH + POI retest",g_brainVotes="",g_brainMacro="UNAVAILABLE",g_journalBest="UNAVAILABLE",g_lastCloseReason="",g_lossBlockSym="";
double g_focusScore=0,g_focusDest=0,g_focusDist=0,g_journalWinRate=-1,g_journalExpectancy=0,g_tradeDest=0,g_tradeInval=0;
double g_brainMacroScore=0,g_brainUsdStrength=0,g_brainGold24hPct=0; bool g_brainGoldOk=false; int g_brainDxyBias=0; bool g_brainDxyOk=false;
int g_focusBias=0,g_brainAgree=0,g_brainVoteOf=0,g_journalTrades=0;
datetime g_cooldownUntil=0,g_lossBlockUntil=0;
// Live pulse (1.0.89): forming-candle Homma/momentum/news insight updates
// every scan tick; it never authorizes entry by itself. Closed-candle
// score + setup + guards remain the only trade gate.
string g_brainHomma="forming",g_brainMomentum="flat",g_brainNews="news check pending",g_brainCancel="waiting closed-candle trigger";
double g_focusClosedScore=0,g_brainPulseAdj=0; int g_brainNextCheckSec=0; datetime g_brainPulseAt=0;
// Stateful trigger / armed POI (1.0.90 calibration): sweep -> BOS -> POI
// retest tracked over time, not required on one candle. POI zone exported
// for pending-limit arming + proximity alert (within 0.25 ATR).
double g_poiPrice=0,g_poiSl=0,g_poiTp=0,g_poiAtr=0; bool g_poiBull=false; string g_poiSym=""; datetime g_poiArmedAt=0;
string g_triggerState="IDLE";

// Deliberately conservative deterministic closed-candle strategy parameters.
#define HEARTBEAT_STALE_SECONDS 15
#define RECENT_BARS 30
#define ATR_PERIOD 14
#define FVG_MAX_AGE 15
#define SWING_LOOKBACK 8
int QuoteFreshnessSeconds(string sym){
   int limit=MathMax(1,InpQuoteFreshnessSeconds);
   string u=sym;StringToUpper(u);
   if(StringFind(u,"XAU")>=0||StringFind(u,"XAG")>=0||StringFind(u,"BTC")>=0||StringFind(u,"ETH")>=0||StringFind(u,"NAS")>=0||StringFind(u,"US30")>=0||StringFind(u,"USOIL")>=0)limit=MathMin(limit,8);
   return limit;
}
bool QuoteFresh(string sym,MqlTick &q){return q.time>0&&TimeCurrent()>=q.time&&TimeCurrent()-q.time<=QuoteFreshnessSeconds(sym);}
double g_confluenceScore=0; string g_confluenceDetail="";
string g_state="READY",g_terminalToken="",g_terminalId="",g_lastSignal="",g_lastReason="Not started",g_lastError="";
bool g_fileBridge=false;
bool g_configValid=true;
long g_claimTick=0;
datetime g_lastAliveLog=0;
bool g_claimLogInit=false,g_claimLogConnected=false,g_claimLogAccount=false,g_claimLogExpert=false,g_claimLogTrade=false;
bool g_tradingEnabled=false;
bool g_stopCloseoutPending=false; datetime g_lastStopCloseoutAttemptUtc=0;
string g_eaInstanceId="";
long g_eaStartedAtMs=0;
string g_symbols[],g_tfs[]; string g_analyzerSymbol="",g_analyzerTimeframe=""; string g_strategy="ict-silver-bullet"; double g_riskPercent=0.5,g_dailyLossPercent=1.0,g_initialVolume=0.01,g_maxVolume=0.01; bool g_scalingEnabled=false; bool g_startupRecoveryReady=false,g_journalsLoaded=false; int g_scalingMinClosedTrades=20,g_maxConcurrent=2; string g_sigState="WAIT",g_sigExecutionState="NONE",g_sigSymbol="",g_sigTf="",g_sigDirection="",g_sigRationale="Not scanned",g_sigRetcode="",g_sigDeal="",g_sigOrder="",g_sigPosition="",g_sigCommandId=""; double g_sigEntry=0,g_sigSL=0,g_sigTP=0,g_sigRisk=0,g_sigRequestedVolume=0,g_sigExecutedVolume=0,g_sigActualEntry=0,g_sigConfidence=0; datetime g_sigSubmittedAt=0,g_sigOpenedAt=0; string g_newsStatus="UNKNOWN",g_newsDetail="NEWS UNKNOWN: no authenticated verdict",g_newsSource="",g_newsEvent="",g_newsCurrency=""; string g_newsMapJson="{}"; datetime g_newsMapAt=0; long g_newsRetrievedMs=0,g_newsCoverageFromMs=0,g_newsCoverageToMs=0,g_newsEventMs=0,g_newsBlackoutStartMs=0,g_newsBlackoutEndMs=0; int g_cursor=0; int g_scanCursor=0; datetime g_lastScan=0,g_lastHeartbeat=0,g_lastAuthenticatedBridgeUtc=0,g_lastHeartbeatAcceptedUtc=0; double g_dayStartEquity=0; string g_sizeSymbol="",g_sizeReason="Awaiting first setup sizing"; double g_sizeLot=0,g_sizeRiskBudget=0,g_sizeMargin=0,g_sizeSlDistance=0; bool g_sizeMarginOk=false; int g_day=-1; datetime g_liveAuthorizedUntil=0,g_lastStopAckAttemptUtc=0; bool g_dailyLossLocked=false;
datetime g_lastMainDiscoveryCheck=0; bool g_mainLeaseReady=false; string g_mainDiscoveryStatus="OFFLINE"; string g_dailyRiskStatus="UNKNOWN"; double g_dailyRiskUsedPct=-1.0;
string g_processed[],g_ackOutcomes[],g_ackMessages[],g_ackResults[]; string g_seenSignals[]; string g_lastCommand="";
string g_opRequest[],g_opAction[],g_opTicket[],g_opStatus[],g_opPhase[],g_opMessage[]; datetime g_opStarted[];
// Forward declarations for shared parsers/serializers used by early config validation.
void SplitCsv(string src,string &out[]);
ENUM_TIMEFRAMES ParseTF(string s);
bool Finite(double x);
string Esc(string s);
string JStr(string j,string key,string def);
bool Ack(string id,string outcome,string msg,string resultJson="");
bool WriteClaimFile();
void PollFileCommand();
string SymbolTradeModeText(long mode);
double AplusSpreadRatio(string sym);
bool PendingType(long typ){return typ==ORDER_TYPE_BUY_LIMIT||typ==ORDER_TYPE_SELL_LIMIT||typ==ORDER_TYPE_BUY_STOP||typ==ORDER_TYPE_SELL_STOP||typ==ORDER_TYPE_BUY_STOP_LIMIT||typ==ORDER_TYPE_SELL_STOP_LIMIT;}

string Trim(string s){ StringTrimLeft(s); StringTrimRight(s); return s; }
string IsoUtc(datetime value){ MqlDateTime x; TimeToStruct(value,x); return StringFormat("%04d-%02d-%02dT%02d:%02d:%02dZ",x.year,x.mon,x.day,x.hour,x.min,x.sec); }
string BrokerTime(datetime value){if(value<=0)return "UNAVAILABLE";MqlDateTime x;TimeToStruct(value,x);return StringFormat("%04d-%02d-%02d %02d:%02d:%02d (broker server time)",x.year,x.mon,x.day,x.hour,x.min,x.sec);}
int StableHash(string value){long h=0;for(int i=0;i<StringLen(value);i++)h=(h*31+StringGetCharacter(value,i))%2147483647;return (int)h;}
int ServerHash(){return StableHash(AccountInfoString(ACCOUNT_SERVER));}
string DayKey(){ MqlDateTime x; TimeToStruct(TimeCurrent(),x); return StringFormat("DFX_%I64d_%d_%04d%03d",AccountInfoInteger(ACCOUNT_LOGIN),ServerHash(),x.year,x.day_of_year); }
string DailyRiskBaselineKey(){return DayKey()+"_ACCT_EQUITY_V2";}
string ObjectAt(string text,int p){ if(p<0||StringGetCharacter(text,p)!='{')return ""; int depth=0;bool quoted=false,esc=false;for(int i=p;i<StringLen(text);i++){ushort ch=StringGetCharacter(text,i);if(quoted){if(esc)esc=false;else if(ch=='\\')esc=true;else if(ch=='\"')quoted=false;}else if(ch=='\"')quoted=true;else if(ch=='{')depth++;else if(ch=='}'&&--depth==0)return StringSubstr(text,p,i-p+1);}return "";}
string ConfigObject(string obj){ int p=StringFind(obj,"\"config\""); if(p<0)return ""; p=StringFind(obj,"{",p); if(p<0)return ""; int depth=0; bool quoted=false,esc=false; for(int i=p;i<StringLen(obj);i++){ushort ch=StringGetCharacter(obj,i); if(quoted){if(esc)esc=false;else if(ch=='\\')esc=true;else if(ch=='\"')quoted=false;}else if(ch=='\"')quoted=true;else if(ch=='{')depth++;else if(ch=='}'&&--depth==0)return StringSubstr(obj,p,i-p+1);} return ""; }
string JArray(string obj,string key){int p=StringFind(obj,"\""+key+"\"");if(p<0)return "";p=StringFind(obj,"[",p);if(p<0)return "";int e=StringFind(obj,"]",p);return e<0?"":StringSubstr(obj,p,e-p+1);}
bool ParseList(string json,string key,string &out[]){string a=JArray(json,key);if(a=="")return false;int l=StringFind(a,"["),e=StringFind(a,"]",l);if(l<0||e<0)return false;string raw=StringSubstr(a,l+1,e-l-1);StringReplace(raw,"\"","");SplitCsv(raw,out);if(ArraySize(out)<1)return false;for(int i=0;i<ArraySize(out);i++)if(out[i]=="")return false;return true;}
bool ValidConfig(string cfg,string &syms[],string &tfs[],double &risk,double &daily,int &concurrent,string &why){g_scanOnly=(JStr(cfg,"scan_only",g_scanOnly?"true":"false")=="true");string requested=JStr(cfg,"strategy","");if(requested!="smc-confluence-1.0.0"&&requested!="ict-silver-bullet"&&requested!="wyckoff-schematics"&&requested!="supply-and-demand"&&requested!="breakout-momentum"&&requested!="mean-reversion"&&requested!="trend-following"&&requested!="liquidity-stop-hunts"){why="Unsupported managed strategy identifier";return false;}if(!ParseList(cfg,"symbols",syms)||!ParseList(cfg,"timeframes",tfs)){why="symbols and timeframes must be non-empty arrays";return false;}for(int i=0;i<ArraySize(syms);i++){if(StringLen(syms[i])<1||StringLen(syms[i])>64){why="Invalid symbol list";return false;}for(int j=0;j<i;j++)if(syms[i]==syms[j]){why="Duplicate symbol";return false;}}for(int i=0;i<ArraySize(tfs);i++){if(ParseTF(tfs[i])==PERIOD_CURRENT){why="Unsupported timeframe: "+tfs[i];return false;}for(int j=0;j<i;j++)if(tfs[i]==tfs[j]){why="Duplicate timeframe";return false;}}string rs=JStr(cfg,"risk_percent",DoubleToString(InpRiskPercent,4)),ds=JStr(cfg,"max_daily_loss_percent",DoubleToString(InpMaxDailyLossPercent,4)),cs=JStr(cfg,"max_concurrent_positions",IntegerToString(InpMaxConcurrentPositions));risk=StringToDouble(rs);daily=StringToDouble(ds);double cv=StringToDouble(cs);if(!Finite(risk)||risk<=0||risk>0.5||!Finite(daily)||daily<=0||daily>1.0||!Finite(cv)||cv<1||cv>1000||MathFloor(cv)!=cv){why="Invalid risk or position-limit configuration";return false;}concurrent=(int)cv;double iv=StringToDouble(JStr(cfg,"initial_volume",DoubleToString(InpInitialVolume,4))),mv=StringToDouble(JStr(cfg,"max_volume",DoubleToString(InpMaxVolume,4)));string scale=JStr(cfg,"scaling_enabled",InpScalingEnabled?"true":"false");if(!Finite(iv)||!Finite(mv)||iv<=0||mv<iv||StringToInteger(JStr(cfg,"scaling_min_closed_trades",IntegerToString(InpScalingMinClosedTrades)))<20){why="Invalid volume scaling configuration";return false;}g_initialVolume=iv;g_maxVolume=mv;g_scalingEnabled=(scale=="true");g_scalingMinClosedTrades=(int)StringToInteger(JStr(cfg,"scaling_min_closed_trades",IntegerToString(InpScalingMinClosedTrades)));g_strategy=requested;return true;}
string JsonArray(string &a[]){string r="[";for(int i=0;i<ArraySize(a);i++){if(i)r+=",";r+="\""+Esc(a[i])+"\"";}return r+"]";}
bool MarketReady(string sym,ENUM_TIMEFRAMES tf){ MqlRates rates[]; ArraySetAsSeries(rates,true); if(CopyRates(sym,tf,0,2,rates)<2)return false; return rates[0].time>0 && TimeCurrent()-rates[0].time<=MathMax(120,PeriodSeconds(tf)*3); }
string NormalizeSymbolName(string sym){
   string u=sym;StringToUpper(u);string out="";
   for(int i=0;i<StringLen(u);i++){ushort c=StringGetCharacter(u,i);
      if((c>='A'&&c<='Z')||(c>='0'&&c<='9'))out+=ShortToString(c);}
   return out;
}
bool SymbolSpecsValid(string sym,string &why){
   if(!SymbolSelect(sym,true)){why="not selectable in terminal catalogue";return false;}
   long mode=SymbolInfoInteger(sym,SYMBOL_TRADE_MODE);
   if(mode!=SYMBOL_TRADE_MODE_FULL){why="trade mode "+SymbolTradeModeText(mode)+" is not FULL";return false;}
   double point=SymbolInfoDouble(sym,SYMBOL_POINT),tick=SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_SIZE);
   double tickValue=SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_VALUE);
   double contract=SymbolInfoDouble(sym,SYMBOL_TRADE_CONTRACT_SIZE);
   double vmin=SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN),vmax=SymbolInfoDouble(sym,SYMBOL_VOLUME_MAX),vstep=SymbolInfoDouble(sym,SYMBOL_VOLUME_STEP);
   long digits=SymbolInfoInteger(sym,SYMBOL_DIGITS);
   if(!Finite(point)||point<=0||!Finite(tick)||tick<=0||!Finite(tickValue)||tickValue<=0||
      !Finite(contract)||contract<=0||!Finite(vmin)||vmin<=0||!Finite(vmax)||vmax<vmin||
      !Finite(vstep)||vstep<=0||vstep>vmax||digits<0||digits>8){
      why="invalid terminal specs (point/tick/tick-value/contract/volume/digits)";return false;}
   if(SymbolInfoString(sym,SYMBOL_CURRENCY_PROFIT)==""){why="profit currency unavailable from terminal";return false;}
   MqlTick q;if(!SymbolInfoTick(sym,q)||!Finite(q.bid)||!Finite(q.ask)||q.bid<=0||q.ask<q.bid){
      why="no two-sided terminal quote";return false;}
   return true;
}
string CanonicalAliases(string canonical,string &aliases[]){
   ArrayResize(aliases,1);aliases[0]=canonical;
   string extra="";
   if(canonical=="US30")extra="DJ30,US30USD,WS30,WALLSTREET30,DOW30";
   else if(canonical=="US100")extra="NAS100,USTEC,US100USD,NASDAQ100,USTECH100";
   else if(canonical=="SPX500")extra="US500,SPX500USD,USSP500,SP500";
   else if(canonical=="XAUUSD")extra="GOLD,XAUUSDUSD";
   else if(canonical=="XAGUSD")extra="SILVER";
   else if(canonical=="BTCUSD")extra="BTCUSDUSD,XBTUSD";
   else if(canonical=="ETHUSD")extra="ETHUSDUSD";
   if(extra!=""){string parts[];StringSplit(extra,',',parts);
      for(int i=0;i<ArraySize(parts);i++){int n=ArraySize(aliases);ArrayResize(aliases,n+1);aliases[n]=parts[i];}}
   return canonical;
}
// Terminal-resolved symbol: enumerate the full catalogue (not Market Watch
// only, not a hardcoded suffix list). Exact canonical/alias wins. A single
// suffixed variant (EURUSDm, XAUUSD.a, US30.cash) is accepted; multiple
// distinct non-exact variants are ambiguous (cent/micro/standard account
// types price differently) and fail closed for operator selection.
bool ResolveTerminalSymbol(string canonical,string &resolved,string &why){
   resolved="";why="";
   string aliases[];CanonicalAliases(canonical,aliases);
   string exact="",variants[];int variantCount=0;
   int total=SymbolsTotal(false);
   if(total<=0){why=canonical+": terminal symbol catalogue unavailable";return false;}
   for(int i=0;i<total;i++){
      string name=SymbolName(i,false);if(name=="")continue;
      string norm=NormalizeSymbolName(name);
      for(int a=0;a<ArraySize(aliases);a++){
         string alias=NormalizeSymbolName(aliases[a]);
         if(norm==alias){if(exact==""||name==canonical)exact=name;}
         else if(StringFind(norm,alias)==0&&StringLen(norm)>StringLen(alias)){
            bool seen=false;for(int v=0;v<variantCount;v++)if(variants[v]==name)seen=true;
            if(!seen){ArrayResize(variants,variantCount+1);variants[variantCount++]=name;}
         }
      }
   }
   string candidate=exact;
   if(candidate==""){
      if(variantCount==0){why=canonical+": not in terminal catalogue";return false;}
      if(variantCount>1){why=canonical+": ambiguous terminal variants ("+variants[0]+", "+variants[1]+
         (variantCount>2?", ...":"")+"); select the exact broker symbol explicitly";return false;}
      candidate=variants[0];
   }
   if(!SymbolSpecsValid(candidate,why)){why=canonical+" -> "+candidate+": "+why;return false;}
   resolved=candidate;return true;
}
bool AplusInUniverse(string sym){
   string norm=NormalizeSymbolName(sym);
   for(int i=0;i<ArraySize(APLUS_UNIVERSE);i++){
      string aliases[];CanonicalAliases(APLUS_UNIVERSE[i],aliases);
      for(int a=0;a<ArraySize(aliases);a++)
         if(StringFind(norm,NormalizeSymbolName(aliases[a]))==0)return true;
   }
   return false;
}
bool CandleDepthOk(string sym,string &why){
   // Closed-candle depth the scanner actually consumes: M5 setup 90,
   // M15/H1/H4 structure+EMA 80. Thin history fails closed per symbol
   // instead of scoring from defaults.
   ENUM_TIMEFRAMES tfs[4]={PERIOD_M5,PERIOD_M15,PERIOD_H1,PERIOD_H4};
   int need[4]={90,80,80,80};string labels[4]={"M5","M15","H1","H4"};
   for(int i=0;i<4;i++){MqlRates r[];ArraySetAsSeries(r,true);
      int got=CopyRates(sym,tfs[i],1,need[i],r);
      if(got<need[i]){why=sym+" "+labels[i]+" closed candles "+IntegerToString(MathMax(got,0))+
         "/"+IntegerToString(need[i]);return false;}}
   why="";return true;
}
bool ExpandMarketWatchSymbols(string &symbols[],string &why){
   bool wantAuto=(ArraySize(symbols)==1&&StringCompare(symbols[0],"AUTO",false)==0);
   string resolved[];string missing="";
   g_universeResolved=0;g_universeMissing=0;
   for(int i=0;i<ArraySize(APLUS_UNIVERSE);i++){
      string canonical=APLUS_UNIVERSE[i];
      if(!wantAuto){
         bool asked=false;
         for(int j=0;j<ArraySize(symbols);j++){
            string askedNorm=NormalizeSymbolName(symbols[j]);
            string aliases[];CanonicalAliases(canonical,aliases);
            for(int a=0;a<ArraySize(aliases);a++)
               if(StringFind(askedNorm,NormalizeSymbolName(aliases[a]))==0)asked=true;
         }
         if(!asked)continue;
      }
      // An explicitly named exact terminal symbol is honoured as-is
      // (operator disambiguation); AUTO/canonical names resolve above.
      string exactAsked="";
      if(!wantAuto)for(int j=0;j<ArraySize(symbols);j++){
         string w;if(SymbolSpecsValid(symbols[j],w)&&AplusInUniverse(symbols[j]))exactAsked=symbols[j];}
      string sym="",rwhy="";bool ok=false;
      if(exactAsked!=""&&StringFind(NormalizeSymbolName(exactAsked),NormalizeSymbolName(canonical))==0){
         sym=exactAsked;ok=true;
      }else ok=ResolveTerminalSymbol(canonical,sym,rwhy);
      if(!ok){g_universeMissing++;if(missing!="")missing+="; ";missing+=rwhy;continue;}
      bool dup=false;for(int d=0;d<ArraySize(resolved);d++)if(resolved[d]==sym)dup=true;
      if(!dup){int n=ArraySize(resolved);ArrayResize(resolved,n+1);resolved[n]=sym;g_universeResolved++;}
   }
   g_universeDetail=missing;
   if(ArraySize(resolved)==0){
      why="No locked-universe symbol resolved from the terminal catalogue. "+missing;return false;}
   if(g_universeMissing>0)PrintFormat("UNIVERSE resolved=%d missing=%d detail=%s",
      g_universeResolved,g_universeMissing,missing);
   ArrayCopy(symbols,resolved);
   return true;
}
bool Finite(double x);
string Esc(string s);
string JStr(string j,string key,string def);
bool Ack(string id,string outcome,string msg,string resultJson="");
bool WriteClaimFile();
void PollFileCommand();

bool Finite(double x){ return MathIsValidNumber(x) && x!=EMPTY_VALUE; }
string Esc(string s){ StringReplace(s,"\\","\\\\"); StringReplace(s,"\"","\\\""); StringReplace(s,"\r",""); StringReplace(s,"\n","\\n"); return s; }
string JStr(string j,string key,string def=""){ string k="\""+key+"\""; int p=StringFind(j,k); if(p<0)return def; p=StringFind(j,":",p+StringLen(k)); if(p<0)return def; p++; while(p<StringLen(j)&&(StringGetCharacter(j,p)==' '||StringGetCharacter(j,p)=='\t'))p++; if(StringGetCharacter(j,p)=='\"'){int e=p+1; while(e<StringLen(j)){if(StringGetCharacter(j,e)=='\"'&&StringGetCharacter(j,e-1)!='\\')break;e++;} return StringSubstr(j,p+1,e-p-1);} int e=p; while(e<StringLen(j)&&StringGetCharacter(j,e)!=','&&StringGetCharacter(j,e)!='}'&&StringGetCharacter(j,e)!=']')e++; return Trim(StringSubstr(j,p,e-p)); }
double JNum(string j,string k,double d){string s=JStr(j,k,""); if(s=="")return d; return StringToDouble(s);}
void RevokeSession(string reason){if(g_fileBridge)return;g_state="STOPPED";g_terminalToken="";g_lastAuthenticatedBridgeUtc=0;g_lastError=reason;g_lastReason="Bridge authorization revoked; fresh pairing code and EA reinitialization required";FileDelete("DestinedFX_terminal_token.txt");}
int WebRequestRetry(string method,string url,string headers,int timeout,char &data[],char &result[],string &respHeaders){ ResetLastError(); int code=WebRequest(method,url,headers,timeout,data,result,respHeaders); if(code==-1&&GetLastError()==4014){ string alt=url; if(StringFind(alt,"127.0.0.1")>=0)StringReplace(alt,"127.0.0.1","localhost"); else if(StringFind(alt,"localhost")>=0)StringReplace(alt,"localhost","127.0.0.1"); if(alt!=url){ ResetLastError(); int altCode=WebRequest(method,alt,headers,timeout,data,result,respHeaders); if(altCode>=0)return altCode; } } return code; }
string Api(string method,string path,string body="",bool auth=true){ if(g_fileBridge)return ""; string url=g_bridgeBaseURL+path; char data[],result[]; string headers="Content-Type: application/json\r\n"; if(auth&&g_terminalToken!="")headers+="Authorization: Bearer "+g_terminalToken+"\r\n"; if(InpCloudflareAccessClientId!=""&&InpCloudflareAccessClientSecret!="")headers+="Cf-Access-Client-Id: "+InpCloudflareAccessClientId+"\r\nCf-Access-Client-Secret: "+InpCloudflareAccessClientSecret+"\r\n"; if(body!=""){int n=StringToCharArray(body,data,0,WHOLE_ARRAY,CP_UTF8);if(n>0&&data[n-1]==0)ArrayResize(data,n-1);}else ArrayResize(data,0); string respHeaders; int code=WebRequestRetry(method,url,headers,3000,data,result,respHeaders); if(auth&&(code==401||code==403)){RevokeSession(StringFormat("Authenticated bridge request returned HTTP %d; session revoked",code));return "";} if(code<200||code>=300){int err=GetLastError(); if(code==-1&&(err==4014||err==4060))g_lastError=StringFormat("WebRequest blocked error=%d url=%s",err,url); else g_lastError=StringFormat("WebRequest %s %s returned %d, error %d",method,path,code,err); return "";} if(auth)g_lastAuthenticatedBridgeUtc=TimeGMT(); return CharArrayToString(result,0,-1,CP_UTF8); }
bool RefreshMainDiscovery(){
   if(g_fileBridge){
      // File bridge conveys the server LIVE lease in each command (bound
      // login/server/expiry, see ApplyConveyedLiveLease). Without a current
      // conveyed lease, LIVE entries fail closed in the EA itself; DEMO
      // needs no lease. Never report lease-ready from transport alone.
      bool leaseOk=(g_expectedAccountMode!="LIVE"||g_scanOnly||
         (g_liveAuthorizedUntil>0&&TimeGMT()<g_liveAuthorizedUntil));
      g_mainLeaseReady=leaseOk;
      g_mainDiscoveryStatus=leaseOk?"ONLINE":"LIVE_LEASE_MISSING";
      return leaseOk;
   }
   g_mainLeaseReady=false;
   g_mainDiscoveryStatus="OFFLINE";
   g_lastMainDiscoveryCheck=TimeGMT();
   string discovery=Api("GET","/bridge/discovery","",false);
   if(discovery=="")return false;
   string status=JStr(discovery,"status","OFFLINE");
   string mainUrl=JStr(discovery,"main_bridge_url","");
   string codespace=JStr(discovery,"codespace_name","");
   if(status!="ONLINE"||mainUrl==""||codespace==""){
      g_mainDiscoveryStatus=status;
      g_lastReason=JStr(discovery,"message","Main Bridge OFFLINE - auto-wake in progress");
      return false;
   }
   // Public URL is authenticated and checked for display/identity only. Terminal traffic
   // continues through the fixed local Main adapter, never a pasted or external URL.
   if(StringFind(mainUrl,"https://"+codespace+"-8000.")!=0||
      (StringFind(mainUrl,".app.github.dev")<0&&StringFind(mainUrl,".preview.app.github.dev")<0&&StringFind(mainUrl,".githubpreview.dev")<0)){
      g_lastReason="Render Support returned an invalid Main Codespaces identity";
      return false;
   }
   string summary=Api("GET","/health/main-summary","",false);
   if(summary=="")return false;
   bool roleOk=JStr(summary,"bridge_role","")=="MAIN";
   bool configured=JStr(summary,"live_execution_configured","false")=="true";
   bool enabled=JStr(summary,"live_execution_enabled","false")=="true";
   bool leaseOk=JStr(summary,"main_lease_status","")=="ONLINE";
   if(!roleOk||!configured||!enabled||!leaseOk){
      g_lastReason="Codespaces Main lease is not active; new LIVE entries blocked";
      return false;
   }
   g_mainDiscoveryStatus="ONLINE";
   g_mainLeaseReady=true;
   g_lastReason="Main Bridge ONLINE via Codespaces; LIVE execution lease verified";
   return true;
}
// Never trust a cached positive LIVE lease: revalidate Main registration before every LIVE entry.
bool MainExecutionLeaseReady(){
   return RefreshMainDiscovery();
}

bool NewsCurrencies(string sym,string &ccys[]){
   ArrayResize(ccys,0);
   string base=SymbolInfoString(sym,SYMBOL_CURRENCY_BASE);
   string profit=SymbolInfoString(sym,SYMBOL_CURRENCY_PROFIT);
   if(base!=""){ArrayResize(ccys,1);ccys[0]=base;}
   if(profit!=""&&profit!=base){int n=ArraySize(ccys);ArrayResize(ccys,n+1);ccys[n]=profit;}
   if(ArraySize(ccys)>0)return true;
   // Indices/crypto/metals often report empty base/profit currencies.
   // Map by canonical identity; unknown identity fails closed below.
   string norm=NormalizeSymbolName(sym);
   string mapped="";
   if(StringFind(norm,"US30")==0||StringFind(norm,"DJ30")==0||StringFind(norm,"US100")==0||
      StringFind(norm,"NAS")==0||StringFind(norm,"USTEC")==0||StringFind(norm,"SPX")==0||
      StringFind(norm,"US500")==0||StringFind(norm,"BTC")==0||StringFind(norm,"ETH")==0||
      StringFind(norm,"XAU")==0||StringFind(norm,"XAG")==0||StringFind(norm,"GOLD")==0||
      StringFind(norm,"SILVER")==0)mapped="USD";
   else if(StringFind(norm,"GER40")==0||StringFind(norm,"DAX")==0)mapped="EUR";
   else if(StringFind(norm,"UK100")==0||StringFind(norm,"FTSE")==0)mapped="GBP";
   else if(StringFind(norm,"JPN225")==0||StringFind(norm,"JP225")==0)mapped="JPY";
   if(mapped=="")return false;
   ArrayResize(ccys,1);ccys[0]=mapped;return true;
}
bool FileModeNewsClear(string sym){
   // File-bridge mode has no WebRequest news verdict (Api() is empty).
   // Use the MT5 economic calendar: high-impact events for the symbol
   // currencies within +/-15 minutes block. Calendar unavailable, unknown
   // symbol currency, or an unresolvable event/country fails closed in
   // DEMO and LIVE alike (demo/live parity); an empty window is clear.
   string ccys[];
   if(!NewsCurrencies(sym,ccys)){
      g_newsStatus="UNKNOWN";g_newsSource="MT5_CALENDAR_FILE_MODE";
      g_newsDetail="NEWS UNKNOWN: symbol currencies unavailable for "+sym+"; entry blocked";
      return false;
   }
   MqlCalendarValue values[];
   // Calendar event times are trade-server time, not GMT: querying
   // with TimeGMT() shifts the blackout window by the broker offset
   // (e.g. FBS GMT+2/+3). Use TimeTradeServer() for both bounds.
   datetime serverNow=TimeTradeServer();
   datetime from=serverNow-APLUS_NEWS_BLACKOUT_SEC,to=serverNow+APLUS_NEWS_BLACKOUT_SEC;
   int count=(serverNow>0)?CalendarValueHistory(values,from,to,NULL,NULL):-1;
   // count==0 is a legitimately empty window (no events), NOT an
   // unavailable calendar; only count<0 is unavailable.
   if(count<0){
      g_newsStatus="UNKNOWN";g_newsSource="MT5_CALENDAR_FILE_MODE";
      g_newsDetail="NEWS UNKNOWN: MT5 calendar unavailable in file mode; entry blocked";
      return false;
   }
   for(int i=0;i<count;i++){
      MqlCalendarEvent event;
      if(!CalendarEventById(values[i].event_id,event)){
         g_newsStatus="UNKNOWN";g_newsSource="MT5_CALENDAR_FILE_MODE";
         g_newsDetail="NEWS UNKNOWN: calendar event could not be resolved; entry blocked";
         return false;
      }
      if(event.importance!=CALENDAR_IMPORTANCE_HIGH)continue;
      MqlCalendarCountry country;
      if(!CalendarCountryById(event.country_id,country)){
         g_newsStatus="UNKNOWN";g_newsSource="MT5_CALENDAR_FILE_MODE";
         g_newsDetail="NEWS UNKNOWN: calendar country could not be resolved; entry blocked";
         return false;
      }
      bool relevant=false;
      for(int c=0;c<ArraySize(ccys);c++)if(country.currency==ccys[c])relevant=true;
      if(!relevant)continue;
      g_newsStatus="HIGH_IMPACT_WINDOW";
      g_newsDetail="High-impact "+country.currency+" news window: "+event.name;
      g_newsSource="MT5_CALENDAR_FILE_MODE";g_newsEvent=event.name;g_newsCurrency=country.currency;
      return false;
   }
   g_newsStatus="CLEAR";g_newsDetail="No high-impact calendar event in window";g_newsSource="MT5_CALENDAR_FILE_MODE";
   return true;
}
bool NewsClear(string sym){if(g_fileBridge)return FileModeNewsClear(sym);g_newsStatus="UNKNOWN";g_newsDetail="NEWS UNKNOWN: authenticated news provider unavailable";g_newsSource="";g_newsEvent="";g_newsCurrency="";g_newsRetrievedMs=0;g_newsCoverageFromMs=0;g_newsCoverageToMs=0;g_newsEventMs=0;g_newsBlackoutStartMs=0;g_newsBlackoutEndMs=0;string r=Api("GET","/v1/terminal/news-verdict?symbol="+sym);if(r=="")return false;string status=JStr(r,"status","UNKNOWN"),detail=JStr(r,"detail","NEWS UNKNOWN: malformed verdict"),source=JStr(r,"source","");long retrieved=(long)JNum(r,"retrieved_at_ms",0),from=(long)JNum(r,"coverage_from_ms",0),to=(long)JNum(r,"coverage_to_ms",0),eventMs=(long)JNum(r,"event_time_ms",0),before=(long)JNum(r,"blackout_before_seconds",1800),after=(long)JNum(r,"blackout_after_seconds",1800),maxAge=(long)JNum(r,"max_age_seconds",120),effectiveMaxAge=MathMin((long)InpNewsFreshnessSeconds,MathMin((long)120,maxAge>0?maxAge:(long)120)),nowMs=(long)TimeGMT()*1000;g_newsStatus=(status=="HIGH_IMPACT_WINDOW"?status:"UNKNOWN");g_newsDetail=detail;g_newsSource=source;g_newsEvent=JStr(r,"event","");g_newsCurrency=JStr(r,"currency","");g_newsRetrievedMs=retrieved;g_newsCoverageFromMs=from;g_newsCoverageToMs=to;g_newsEventMs=eventMs;g_newsBlackoutStartMs=eventMs-before*1000;g_newsBlackoutEndMs=eventMs+after*1000;if(status!="CLEAR"||source==""||retrieved<=0||from>nowMs||to<nowMs+before*1000||nowMs-retrieved>effectiveMaxAge*1000){return false;}g_newsStatus=status;return true;}
bool ReadBinaryJournal(string name,string &text){
   text="";
   int h=FileOpen(name,FILE_READ|FILE_BIN);
   if(h==INVALID_HANDLE)return false;
   ulong size=FileSize(h);
   if(size>1048576){FileClose(h);return false;}
   uchar bytes[]; ArrayResize(bytes,(int)size);
   uint got=size==0?0:FileReadArray(h,bytes,0,(int)size);
   FileClose(h);
   if(got!=(uint)size)return false;
   text=size==0?"":CharArrayToString(bytes,0,(int)size,CP_UTF8);
   uchar roundtrip[]; int encoded=StringToCharArray(text,roundtrip,0,WHOLE_ARRAY,CP_UTF8);
   if(encoded>0&&roundtrip[encoded-1]==0)encoded--;
   if((uint)encoded!=(uint)size)return false;
   for(int i=0;i<encoded;i++)if(roundtrip[i]!=bytes[i])return false;
   return true;
}
bool ReadJournalRecovered(string name,string &text){
   if(ReadBinaryJournal(name,text))return true;
   string backup=name+".bak",temporary=name+".tmp";
   if(ReadBinaryJournal(backup,text)){
      if(FileIsExist(name)&&!FileDelete(name))return false;
      if(!FileMove(backup,0,name,FILE_REWRITE))return false;
      return ReadBinaryJournal(name,text);
   }
   if(ReadBinaryJournal(temporary,text)){
      if(FileIsExist(name)&&!FileDelete(name))return false;
      if(!FileMove(temporary,0,name,FILE_REWRITE))return false;
      return ReadBinaryJournal(name,text);
   }
   return false;
}
string ReadToken(){string text;if(!ReadJournalRecovered("DestinedFX_terminal_token.txt",text))return "";return Trim(text);}
bool AtomicWrite(string name,string text){
   string tmp=name+".tmp",bak=name+".bak";
   if(FileIsExist(tmp)&&!FileDelete(tmp))return false;
   uchar bytes[]; int encoded=StringToCharArray(text,bytes,0,WHOLE_ARRAY,CP_UTF8);
   if(encoded>0&&bytes[encoded-1]==0)encoded--;
   int h=FileOpen(tmp,FILE_WRITE|FILE_BIN);
   if(h==INVALID_HANDLE)return false;
   uint written=encoded==0?0:FileWriteArray(h,bytes,0,encoded);
   FileFlush(h); ulong tempSize=FileSize(h); FileClose(h);
   if(written!=(uint)encoded||tempSize!=(ulong)encoded){FileDelete(tmp);return false;}
   string verified; if(!ReadBinaryJournal(tmp,verified)||verified!=text){FileDelete(tmp);return false;}
   bool hadOld=FileIsExist(name);
   if(hadOld&&!FileMove(name,0,bak,FILE_REWRITE)){FileDelete(tmp);return false;}
   if(!FileMove(tmp,0,name,FILE_REWRITE)){
      if(hadOld&&!FileIsExist(name)&&FileIsExist(bak))FileMove(bak,0,name,FILE_REWRITE);
      FileDelete(tmp);return false;
   }
   if(!ReadBinaryJournal(name,verified)||verified!=text){
      FileDelete(name);
      if(hadOld&&FileIsExist(bak))FileMove(bak,0,name,FILE_REWRITE);
      return false;
   }
   return true;
}
bool SaveToken(string s){return AtomicWrite("DestinedFX_terminal_token.txt",s);}
string Identity(){return StringFormat("%I64d|%s|%s",AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER),TerminalInfoString(TERMINAL_DATA_PATH));}
string BrokerAccountMode(){long mode=AccountInfoInteger(ACCOUNT_TRADE_MODE);if(mode==ACCOUNT_TRADE_MODE_DEMO)return "DEMO";if(mode==ACCOUNT_TRADE_MODE_REAL)return "LIVE";return "";}
string ServerAccountMode(){string s=AccountInfoString(ACCOUNT_SERVER);StringToUpper(s);if(StringFind(s,"DEMO")>=0||StringFind(s,"TRIAL")>=0)return "DEMO";if(StringFind(s,"LIVE")>=0||StringFind(s,"REAL")>=0)return "LIVE";return "";}
// Before authorization ACCOUNT_TRADE_MODE can report the terminal default
// (often REAL) while the selected server is Deriv-Demo. The server name is
// authoritative when it names a mode; otherwise use the terminal enum only
// after a real connection.
string ClaimActualMode(){
   if(g_expectedAccountMode!="DEMO"&&g_expectedAccountMode!="LIVE")return BrokerAccountMode();
   if(!TerminalInfoInteger(TERMINAL_CONNECTED))return g_expectedAccountMode;
   string serverMode=ServerAccountMode();
   if(serverMode!="")return serverMode;
   string actual=BrokerAccountMode();
   return actual!=""?actual:g_expectedAccountMode;
}
bool ClaimModeMatches(){
   if(g_expectedAccountMode!="DEMO"&&g_expectedAccountMode!="LIVE")return false;
   if(!TerminalInfoInteger(TERMINAL_CONNECTED))return true;
   string actual=ClaimActualMode();
   return actual==""||actual==g_expectedAccountMode;
}
string SymbolTradeModeText(long mode){
   if(mode==SYMBOL_TRADE_MODE_DISABLED)return "DISABLED";
   if(mode==SYMBOL_TRADE_MODE_LONGONLY)return "LONGONLY";
   if(mode==SYMBOL_TRADE_MODE_SHORTONLY)return "SHORTONLY";
   if(mode==SYMBOL_TRADE_MODE_CLOSEONLY)return "CLOSEONLY";
   if(mode==SYMBOL_TRADE_MODE_FULL)return "FULL";
   return "UNKNOWN";
}
bool AccountModeMatches(){return ClaimModeMatches();}
bool LoadEaConfigFile(){
   int h=FileOpen(InpConfigFile,FILE_READ|FILE_TXT|FILE_ANSI);
   if(h==INVALID_HANDLE){
      PrintFormat("DestinedFXTraderEA CONFIG file=%s loaded=no error=%d",InpConfigFile,GetLastError());
      return false;
   }
   string cfgLogin="",cfgServer="",cfgMode="",cfgBroker="",cfgBridge="",cfgPairing="",cfgScan="";
   while(!FileIsEnding(h)){
      string line=Trim(FileReadString(h));
      if(line==""||StringGetCharacter(line,0)==';'||StringGetCharacter(line,0)=='#')continue;
      int p=StringFind(line,"=");
      if(p<=0)continue;
      string k=Trim(StringSubstr(line,0,p));
      string v=Trim(StringSubstr(line,p+1));
      StringToLower(k);
      if(k=="login")cfgLogin=v;
      else if(k=="server")cfgServer=v;
      else if(k=="mode")cfgMode=v;
      else if(k=="broker")cfgBroker=v;
      else if(k=="bridge_url")cfgBridge=v;
      else if(k=="pairing_code")cfgPairing=v;
      else if(k=="scan_only")cfgScan=v;
   }
   FileClose(h);
   if(cfgLogin!="")g_expectedLogin=cfgLogin;
   if(cfgServer!="")g_expectedServer=cfgServer;
   if(cfgMode!=""){StringToUpper(cfgMode);if(g_expectedAccountMode=="")g_expectedAccountMode=cfgMode;else if(g_expectedAccountMode!=cfgMode)PrintFormat("DestinedFXTraderEA MODE CONFLICT preset=%s file=%s using=preset",g_expectedAccountMode,cfgMode);}
   if(cfgBroker!="")g_broker=cfgBroker;
   if(StringFind(cfgBridge,"http")==0)g_bridgeBaseURL=cfgBridge;
   if(cfgPairing!="")g_pairingCode=cfgPairing;
   if(cfgScan=="true")g_scanOnly=true;
   PrintFormat("DestinedFXTraderEA CONFIG file=%s loaded=yes login=%s server=%s mode=%s broker=%s bridge=%s pairing=%s scan_only=%s",
      InpConfigFile,g_expectedLogin,g_expectedServer,g_expectedAccountMode,g_broker,g_bridgeBaseURL,
      g_pairingCode!=""?"yes":"no",g_scanOnly?"true":"false");
   return true;
}
bool AccountIdentityMatches(){return g_expectedLogin!=""&&g_expectedServer!=""&&AccountModeMatches()&&StringFormat("%I64d",AccountInfoInteger(ACCOUNT_LOGIN))==g_expectedLogin&&AccountInfoString(ACCOUNT_SERVER)==g_expectedServer;}
string MakeInstanceId(){return StringFormat("%I64d-%d",AccountInfoInteger(ACCOUNT_LOGIN),StableHash(Identity()));}
bool ClaimInternal(){
   if(g_pairingCode==""){g_lastReason="Pairing code required";return false;}
   if(!AccountIdentityMatches()){g_lastReason=StringFormat("Identity mismatch expected=%s/%s/%s actual=%I64d/%s/%s server_mode=%s",g_expectedLogin,g_expectedServer,g_expectedAccountMode,AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER),BrokerAccountMode(),ServerAccountMode());return false;}
   string b=StringFormat("{\"pairing_code\":\"%s\",\"terminal_instance_id\":\"%s\",\"account\":{\"login\":\"%I64d\",\"server\":\"%s\",\"company\":\"%s\",\"currency\":\"%s\",\"account_mode\":\"%s\"}}",Esc(g_pairingCode),Esc(MakeInstanceId()),AccountInfoInteger(ACCOUNT_LOGIN),Esc(AccountInfoString(ACCOUNT_SERVER)),Esc(AccountInfoString(ACCOUNT_COMPANY)),Esc(AccountInfoString(ACCOUNT_CURRENCY)),Esc(g_expectedAccountMode));
   string r=Api("POST","/v1/terminal/claim",b,false);
   if(r==""){g_lastReason=g_lastError!=""?g_lastError:"Claim returned no response";return false;}
   g_terminalId=JStr(r,"terminal_id");g_terminalToken=JStr(r,"terminal_token");
   if(g_terminalToken==""){g_lastReason="Claim response had no terminal_token";return false;}
   if(!SaveToken(g_terminalToken)){g_terminalToken="";g_lastReason="Claim received but terminal-token persistence failed; refusing authenticated operation";return false;}
   g_lastReason="Terminal claimed";PrintFormat("DestinedFXTraderEA CLAIMED login=%I64d server=%s broker=%s",(long)AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER),g_broker);return true;
}
bool Claim(){
   if(g_fileBridge)return true;
   bool ok=ClaimInternal();
   if(!ok)PrintFormat("DestinedFXTraderEA claim failed login=%I64d server=%s mode=%s actual_mode=%s broker=%s reason=%s",
      (long)AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER),g_expectedAccountMode,BrokerAccountMode(),g_broker,g_lastReason);
   return ok;
}
ENUM_TIMEFRAMES ParseTF(string s){ if(s=="M1")return PERIOD_M1;if(s=="M5")return PERIOD_M5;if(s=="M15")return PERIOD_M15;if(s=="M30")return PERIOD_M30;if(s=="H1")return PERIOD_H1;if(s=="H4")return PERIOD_H4;if(s=="D1")return PERIOD_D1;if(s=="W1")return PERIOD_W1;return PERIOD_CURRENT; }
void SplitCsv(string src,string &out[]){StringSplit(src,',',out);for(int i=0;i<ArraySize(out);i++)out[i]=Trim(out[i]);}
bool IsKillzone(datetime utc){MqlDateTime x;TimeToStruct(utc,x);int m=x.hour*60+x.min;return (m>=420&&m<540)||(m>=810&&m<930)||(m>=1080&&m<1200);}
int CountPositions(){int n=0;for(int i=PositionsTotal()-1;i>=0;i--){ulong t=PositionGetTicket(i);if(t>0)n++;}return n;}
int CountOurPositions(){int n=0;for(int i=PositionsTotal()-1;i>=0;i--){ulong t=PositionGetTicket(i);if(t>0&&PositionGetInteger(POSITION_MAGIC)==(long)InpMagic)n++;}return n;}
string DailyRiskLockKey(){return DayKey()+"_LOCK";}
string DailyRiskWarningKey(string threshold){return DayKey()+"_WARN_"+threshold;}
bool DailyRiskLocked(){string key=DailyRiskLockKey();g_dailyLossLocked=GlobalVariableCheck(key)&&GlobalVariableGet(key)>0.5;return g_dailyLossLocked;}
void NotifyDailyRisk(string threshold,double netPnl,double limit,double usedPct){
   string key=DailyRiskWarningKey(threshold);
   if(GlobalVariableCheck(key))return;
   if(GlobalVariableSet(key,(double)TimeCurrent())==0){Print("DAILY RISK WARNING persistence failed: ",threshold);return;}
   GlobalVariablesFlush();
   string msg=StringFormat("DestinedFX %s: daily net P/L %.2f; loss limit %.2f; %.1f%% consumed. New entries are blocked at 100%%.",threshold,netPnl,limit,usedPct);
   ResetLastError();
   if(!SendNotification(msg))Print(msg," Push notification unavailable; MT5 error=",GetLastError());
}
bool DailyRiskSnapshot(double &closedPnl,double &floatingPnl,double &netPnl,double &limit,double &usedPct){
   closedPnl=0;floatingPnl=0;netPnl=0;limit=0;usedPct=0;
   datetime nowServer=TimeCurrent();
   MqlDateTime dayParts;TimeToStruct(nowServer,dayParts);dayParts.hour=0;dayParts.min=0;dayParts.sec=0;
   datetime dayStart=StructToTime(dayParts);
   string equityKey=DailyRiskBaselineKey();
   if(!GlobalVariableCheck(equityKey)){
      double equity=AccountInfoDouble(ACCOUNT_EQUITY);
      if(!Finite(equity)||equity<=0)return false;
      double baseline=equity;
      if((nowServer-dayStart)>120){
         // Baseline missed (terminal paused overnight / EA restarted after
         // midnight): reconstruct day-start equity from broker history
         // instead of failing closed for the whole day. Baseline =
         // current equity - today's closed deal P/L - floating P/L.
         // Exact when nothing traded today; conservative for positions
         // opened before midnight and closed today (full P/L counted).
         if(!HistorySelect(dayStart,nowServer))return false;
         double closedToday=0;
         for(int i=HistoryDealsTotal()-1;i>=0;i--){
            ulong ticket=HistoryDealGetTicket(i);
            if(ticket==0)continue;
            long entry=HistoryDealGetInteger(ticket,DEAL_ENTRY);
            if(entry!=DEAL_ENTRY_OUT&&entry!=DEAL_ENTRY_OUT_BY&&entry!=DEAL_ENTRY_INOUT)continue;
            closedToday+=HistoryDealGetDouble(ticket,DEAL_PROFIT)
                        +HistoryDealGetDouble(ticket,DEAL_SWAP)
                        +HistoryDealGetDouble(ticket,DEAL_COMMISSION)
                        +HistoryDealGetDouble(ticket,DEAL_FEE);
         }
         double floating=AccountInfoDouble(ACCOUNT_PROFIT);
         if(!Finite(closedToday)||!Finite(floating))return false;
         baseline=equity-closedToday-floating;
         if(!Finite(baseline)||baseline<=0)return false;
         PrintFormat("DAILY RISK baseline reconstructed equity=%.2f closed_today=%.2f floating=%.2f baseline=%.2f",equity,closedToday,floating,baseline);
      }
      if(GlobalVariableSet(equityKey,baseline)==0)return false;
      GlobalVariablesFlush();
   }
   g_dayStartEquity=GlobalVariableGet(equityKey);
   g_day=dayParts.day_of_year;
   if(!Finite(g_dayStartEquity)||g_dayStartEquity<=0||!Finite(g_dailyLossPercent)||g_dailyLossPercent<=0||g_dailyLossPercent>1.0)return false;

   // Account equity is the authoritative aggregate: it includes manual trades, other EAs,
   // realised P/L, commissions, swaps, fees and all live positions. Measuring its change
   // from the saved day-start baseline avoids counting the full lifetime P/L of positions
   // that were already open at midnight.
   double currentEquity=AccountInfoDouble(ACCOUNT_EQUITY);
   if(!Finite(currentEquity))return false;
   netPnl=currentEquity-g_dayStartEquity;
   limit=g_dayStartEquity*g_dailyLossPercent/100.0;
   if(!Finite(netPnl)||!Finite(limit)||limit<=0)return false;
   usedPct=MathMax(0.0,-netPnl)/limit*100.0;
   return Finite(usedPct);
}
bool RiskDayOK(){
   if(DailyRiskLocked()){
      double c,f,n,l,u;
      g_dailyRiskStatus="BREACHED_LOCKED";
      g_dailyRiskUsedPct=DailyRiskSnapshot(c,f,n,l,u)?u:-1.0;
      return false;
   }
   double closedPnl,floatingPnl,netPnl,limit,usedPct;
   if(!DailyRiskSnapshot(closedPnl,floatingPnl,netPnl,limit,usedPct)){
      g_dailyRiskStatus="DATA_UNAVAILABLE";
      g_dailyRiskUsedPct=-1.0;
      g_lastError="DAILY RISK DATA UNAVAILABLE — new entries blocked until broker history and equity baseline can be verified";
      g_lastReason=g_lastError;
      return false;
   }
   g_dailyRiskUsedPct=usedPct;
   if(usedPct>=100.0){
      string lockKey=DailyRiskLockKey();
      g_dailyLossLocked=true;g_dailyRiskStatus="BREACHED_LOCKED";
      if(GlobalVariableSet(lockKey,1.0)==0)Print("CRITICAL: daily loss lock could not be persisted; keeping this EA instance stopped");
      GlobalVariablesFlush();
      g_state="STOPPED";
      g_lastError=StringFormat("DAILY LOSS LIMIT BREACHED — net P/L %.2f; limit %.2f; automatic bot-owned close-out started",netPnl,limit);
      g_lastReason=g_lastError;
      NotifyDailyRisk("100% LIMIT BREACHED",netPnl,limit,usedPct);
      return false;
   }
   g_dailyRiskStatus=usedPct>=90.0?"WARNING_90":(usedPct>=80.0?"WARNING_80":"NORMAL");
   if(usedPct>=80.0)NotifyDailyRisk("80% WARNING",netPnl,limit,usedPct);
   if(usedPct>=90.0)NotifyDailyRisk("90% CRITICAL WARNING",netPnl,limit,usedPct);
   return true;
}
void DailyEmergencyExit(){
   if(!DailyRiskLocked())return;
   g_state="STOPPED";
   if(!AccountIdentityMatches()||!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){
      g_dailyRiskStatus="EXIT_BLOCKED";
      g_lastError="DAILY LOSS LIMIT BREACHED — terminal disconnected, identity mismatched or trading permission unavailable; bot-owned exposure remains unresolved and needs immediate attention";
      g_lastReason=g_lastError;
      return;
   }
   int cancelled=0,cancelUnresolved=0,closed=0,closeUnresolved=0;
   for(int i=OrdersTotal()-1;i>=0;i--){
      ulong ticket=OrderGetTicket(i);
      if(ticket==0||(long)OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic)continue;
      ENUM_ORDER_TYPE type=(ENUM_ORDER_TYPE)OrderGetInteger(ORDER_TYPE);
      if(type!=ORDER_TYPE_BUY_LIMIT&&type!=ORDER_TYPE_SELL_LIMIT&&type!=ORDER_TYPE_BUY_STOP&&type!=ORDER_TYPE_SELL_STOP&&type!=ORDER_TYPE_BUY_STOP_LIMIT&&type!=ORDER_TYPE_SELL_STOP_LIMIT)continue;
      trade.OrderDelete(ticket);
      if(OrderSelect(ticket))cancelUnresolved++;
      else if(HistoryOrderSelect(ticket)){
         ENUM_ORDER_STATE state=(ENUM_ORDER_STATE)HistoryOrderGetInteger(ticket,ORDER_STATE);
         if(state==ORDER_STATE_CANCELED||state==ORDER_STATE_EXPIRED)cancelled++;
         else cancelUnresolved++;
      }else cancelUnresolved++;
   }
   for(int i=PositionsTotal()-1;i>=0;i--){
      ulong ticket=PositionGetTicket(i);
      if(ticket==0||(long)PositionGetInteger(POSITION_MAGIC)!=(long)InpMagic)continue;
      trade.PositionClose(ticket);
      if(PositionSelectByTicket(ticket))closeUnresolved++;
      else closed++;
   }
   if(cancelUnresolved==0&&closeUnresolved==0){
      g_dailyRiskStatus="EXIT_CONFIRMED";
      g_lastError=StringFormat("DAILY LOSS LIMIT BREACHED — broker snapshots confirm %d bot-owned pending orders cancelled and %d bot-owned positions closed; trading remains locked for this broker day",cancelled,closed);
      g_lastReason=g_lastError;
   }else{
      g_dailyRiskStatus="EXIT_PENDING";
      g_lastError=StringFormat("DAILY LOSS LIMIT BREACHED — %d pending-order cancellations and %d position closures remain unconfirmed; trading locked; reconnect/reconcile and intervene if required",cancelUnresolved,closeUnresolved);
      g_lastReason=g_lastError;
   }
}
string TFLabel(ENUM_TIMEFRAMES tf){return EnumToString(tf);}
string SignalKey(string sym,ENUM_TIMEFRAMES tf,datetime bar){return g_strategy+"|"+sym+"|"+TFLabel(tf)+"|"+IntegerToString((int)bar);}
bool Seen(string k){for(int i=0;i<ArraySize(g_seenSignals);i++)if(g_seenSignals[i]==k)return true;return false;}
string SeenFile(){return StringFormat("DestinedFX_seen_%I64d_%d.txt",AccountInfoInteger(ACCOUNT_LOGIN),ServerHash());}
string OrderStateFile(){return StringFormat("DestinedFX_order_%I64d_%d.txt",AccountInfoInteger(ACCOUNT_LOGIN),ServerHash());}
bool PersistOrderState(){string persistedSignal=g_lastSignal;StringReplace(persistedSignal,"|","%7C");string row=g_sigOrder+"|"+g_sigPosition+"|"+g_sigSymbol+"|"+g_sigExecutionState+"|"+DoubleToString(g_sigRequestedVolume,8)+"|"+DoubleToString(g_sigExecutedVolume,8)+"|"+DoubleToString(g_sigSL,10)+"|"+DoubleToString(g_sigTP,10)+"|"+DoubleToString(g_sigActualEntry,10)+"|"+(string)g_sigOpenedAt+"|"+(string)g_sigSubmittedAt+"|"+persistedSignal+"|"+g_sigDirection+"|"+DoubleToString(g_sigEntry,10)+"|"+(string)AccountInfoInteger(ACCOUNT_LOGIN)+"|"+AccountInfoString(ACCOUNT_SERVER)+"|"+BrokerAccountMode()+"|"+g_sigCommandId;return AtomicWrite(OrderStateFile(),row);}
void LoadOrderState(){
   string path=OrderStateFile(),text;
   if(!FileIsExist(path)&&!FileIsExist(path+".bak")&&!FileIsExist(path+".tmp"))return;
   if(!ReadJournalRecovered(path,text)){g_state="STOPPED";g_lastError="Order journal is missing, corrupt, truncated or unrecoverable; trading disabled for manual recovery";return;}
   string trimmed=Trim(text);int nonePos=StringFind(trimmed,"NONE|");if(nonePos>=0&&nonePos<=3){g_lastError="";g_sigExecutionState="NONE";return;}string p[];StringSplit(trimmed,'|',p);
   if(ArraySize(p)>=4&&p[3]=="NONE"&&p[0]==""&&p[2]==""){if(g_lastError=="Order journal is incomplete or corrupt; trading disabled for manual recovery")g_lastError="";return;} if(ArraySize(p)<8||p[0]==""||p[2]==""||p[3]==""){g_state="STOPPED";g_lastError="Order journal is incomplete or corrupt; trading disabled for manual recovery";return;}
   g_sigOrder=p[0];g_sigPosition=p[1];g_sigSymbol=p[2];g_sigExecutionState=p[3];g_sigRequestedVolume=StringToDouble(p[4]);g_sigExecutedVolume=StringToDouble(p[5]);g_sigSL=StringToDouble(p[6]);g_sigTP=StringToDouble(p[7]);
   if(ArraySize(p)>=11){g_sigActualEntry=StringToDouble(p[8]);g_sigOpenedAt=(datetime)StringToInteger(p[9]);g_sigSubmittedAt=(datetime)StringToInteger(p[10]);}
   if(ArraySize(p)>=14){g_lastSignal=p[11];StringReplace(g_lastSignal,"%7C","|");g_sigDirection=p[12];g_sigEntry=StringToDouble(p[13]);}
   if(ArraySize(p)>=17&&((string)AccountInfoInteger(ACCOUNT_LOGIN)!=p[14]||AccountInfoString(ACCOUNT_SERVER)!=p[15]||BrokerAccountMode()!=p[16])){g_state="STOPPED";g_lastError="Order journal account identity does not match this terminal; manual recovery required";return;}
   g_sigCommandId=ArraySize(p)>=18?p[17]:"";
   if(g_sigExecutionState=="SUBMISSION_INTENT"||g_sigExecutionState=="SUBMISSION_UNKNOWN"||g_sigExecutionState=="UNKNOWN_REQUIRES_RECONCILIATION"||g_sigExecutionState=="POSITION_SL_MODIFY_INTENT")g_state="STOPPED";
}
bool PersistSeen(){string text="";for(int i=0;i<ArraySize(g_seenSignals);i++)text+=g_seenSignals[i]+"\n";return AtomicWrite(SeenFile(),text);}
bool Remember(string k){if(Seen(k))return true;int n=ArraySize(g_seenSignals);ArrayResize(g_seenSignals,n+1);g_seenSignals[n]=k;if(n>=1000){for(int i=1;i<n+1;i++)g_seenSignals[i-1]=g_seenSignals[i];ArrayResize(g_seenSignals,n);}if(!PersistSeen()){ArrayResize(g_seenSignals,n);return false;}return true;}
// A qualifying setup requires a recent three-candle directional FVG, CE proximity, killzone,
// and a sweep/rejection plus displacement candle in the same direction. This is a subset, not full app parity.
bool FindSmcIctSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar,bool requireKillzone);
bool FindIctSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,true);}
bool ClosedRates(string sym,ENUM_TIMEFRAMES tf,MqlRates &r[],int need=80){ArraySetAsSeries(r,true);return CopyRates(sym,tf,1,need,r)>=need;}
double OneBuffer(int handle,int buffer,int shift){double v[];ArraySetAsSeries(v,true);if(handle==INVALID_HANDLE||CopyBuffer(handle,buffer,shift,1,v)!=1){if(handle!=INVALID_HANDLE)IndicatorRelease(handle);return EMPTY_VALUE;}double out=v[0];IndicatorRelease(handle);return out;}
double AtrClosed(string sym,ENUM_TIMEFRAMES tf,int shift=1){MqlRates r[];ArraySetAsSeries(r,true);int need=shift+ATR_PERIOD+1;if(CopyRates(sym,tf,0,need,r)<need)return EMPTY_VALUE;double sum=0;for(int i=shift;i<shift+ATR_PERIOD;i++){double tr=MathMax(r[i].high-r[i].low,MathMax(MathAbs(r[i].high-r[i+1].close),MathAbs(r[i].low-r[i+1].close)));sum+=tr;}return sum/ATR_PERIOD;} // manual candle true-range, no indicator
bool QuoteSetup(string sym,bool bull,double &entry,double &sl,double &tp,double risk,string why,datetime bar){MqlTick q;if(!SymbolInfoTick(sym,q)||!Finite(q.bid)||!Finite(q.ask)||q.ask<=q.bid||!QuoteFresh(sym,q)){return false;}entry=bull?q.ask:q.bid;double point=SymbolInfoDouble(sym,SYMBOL_POINT),tick=SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_SIZE);if(point<=0||tick<=0||!Finite(risk)||risk<=0)return false;double minstop=SymbolInfoInteger(sym,SYMBOL_TRADE_STOPS_LEVEL)*point;sl=bull?MathFloor(sl/tick)*tick:MathCeil(sl/tick)*tick;sl=NormalizeDouble(sl,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));double dist=MathAbs(entry-sl);if((bull&&sl>=entry)||(!bull&&sl<=entry)||dist<MathMax(tick,minstop))return false;tp=bull?entry+2.0*dist:entry-2.0*dist;tp=NormalizeDouble(tp,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));return true;}


// ---- Ultra engine: Homma Munehisa candlestick reading (no indicators) ----
// Engulfing, hammer/shooting-star, morning/evening star, three soldiers/crows,
// harami confirmation and doji-at-POI. Strong opposite pattern vetoes entry.
int HommaRead(MqlRates &r[],bool dir,double atr,string &name,bool &opposite){
 name="";opposite=false;int best=0;
 double b0=MathAbs(r[0].close-r[0].open),b1=MathAbs(r[1].close-r[1].open),b2=MathAbs(r[2].close-r[2].open);
 bool up0=r[0].close>r[0].open,up1=r[1].close>r[1].open,up2=r[2].close>r[2].open;
 double rng0=r[0].high-r[0].low;if(rng0<=0)return 0;
 double lw0=MathMin(r[0].open,r[0].close)-r[0].low,uw0=r[0].high-MathMax(r[0].open,r[0].close);
 // engulfing (tsutsumi)
 bool bullEng=up0&&!up1&&r[0].close>=r[1].open&&r[0].open<=r[1].close&&b0>=0.5*atr;
 bool bearEng=!up0&&up1&&r[0].close<=r[1].open&&r[0].open>=r[1].close&&b0>=0.5*atr;
 // hammer (takuri) / shooting star
 bool hammer=lw0>=2.0*MathMax(b0,0.05*atr)&&uw0<=0.35*rng0&&r[0].close>=r[0].low+0.6*rng0;
 bool star=uw0>=2.0*MathMax(b0,0.05*atr)&&lw0<=0.35*rng0&&r[0].close<=r[0].high-0.6*rng0;
 // morning / evening star (sankei)
 bool morning=!up2&&b2>=0.5*atr&&b1<=0.35*b2&&up0&&r[0].close>r[2].open-0.5*b2;
 bool evening=up2&&b2>=0.5*atr&&b1<=0.35*b2&&!up0&&r[0].close<r[2].open+0.5*b2;
 // three white soldiers / three black crows (sanpei)
 bool soldiers=up0&&up1&&up2&&r[0].close>r[1].close&&r[1].close>r[2].close&&b0>=0.4*atr&&b1>=0.4*atr;
 bool crows=!up0&&!up1&&!up2&&r[0].close<r[1].close&&r[1].close<r[2].close&&b0>=0.4*atr&&b1>=0.4*atr;
 // harami + directional confirm, doji indecision at extreme
 bool harami=b1>=0.6*atr&&b0<=0.4*b1&&MathMax(r[0].open,r[0].close)<=MathMax(r[1].open,r[1].close)&&MathMin(r[0].open,r[0].close)>=MathMin(r[1].open,r[1].close);
 bool doji=b0<=0.1*rng0&&rng0>=0.5*atr;
 bool marubozuUp=up0&&b0>=0.9*atr&&lw0<=0.08*rng0&&uw0<=0.08*rng0;
 bool marubozuDn=!up0&&b0>=0.9*atr&&lw0<=0.08*rng0&&uw0<=0.08*rng0;
 bool dragonfly=b0<=0.12*rng0&&lw0>=0.65*rng0&&uw0<=0.15*rng0;
 bool gravestone=b0<=0.12*rng0&&uw0>=0.65*rng0&&lw0<=0.15*rng0;
 bool piercing=up0&&!up1&&b1>=0.5*atr&&r[0].close>(r[1].open+r[1].close)/2.0&&r[0].close<r[1].open;
 bool darkCloud=!up0&&up1&&b1>=0.5*atr&&r[0].close<(r[1].open+r[1].close)/2.0&&r[0].close>r[1].open;
 bool tweezerBot=MathAbs(r[0].low-r[1].low)<=0.08*atr&&lw0>=0.35*rng0&&up0;
 bool tweezerTop=MathAbs(r[0].high-r[1].high)<=0.08*atr&&uw0>=0.35*rng0&&!up0;
 bool beltUp=up0&&b0>=0.7*atr&&lw0<=0.05*rng0;
 bool beltDn=!up0&&b0>=0.7*atr&&uw0<=0.05*rng0;
 if(dir){
  if(marubozuUp||beltUp){best=2;name="Homma marubozu/belt-hold";}
  else if(piercing){best=2;name="Homma piercing-line";}
  else if(dragonfly||tweezerBot){best=2;name="Homma dragonfly/tweezer-bottom";}
  else if(bullEng){best=2;name="Homma bullish-engulfing";}
  else if(morning){best=2;name="Homma morning-star";}
  else if(soldiers){best=2;name="Homma three-soldiers";}
  else if(hammer){best=2;name="Homma hammer";}
  else if(harami&&up0){best=1;name="Homma harami-confirm";}
  else if(doji&&lw0>=uw0){best=1;name="Homma doji-rejection";}
  opposite=bearEng||evening||crows||star||marubozuDn||darkCloud||gravestone||tweezerTop;
 }else{
  if(marubozuDn||beltDn){best=2;name="Homma marubozu/belt-hold";}
  else if(darkCloud){best=2;name="Homma dark-cloud-cover";}
  else if(gravestone||tweezerTop){best=2;name="Homma gravestone/tweezer-top";}
  else if(bearEng){best=2;name="Homma bearish-engulfing";}
  else if(evening){best=2;name="Homma evening-star";}
  else if(crows){best=2;name="Homma three-crows";}
  else if(star){best=2;name="Homma shooting-star";}
  else if(harami&&!up0){best=1;name="Homma harami-confirm";}
  else if(doji&&uw0>=lw0){best=1;name="Homma doji-rejection";}
  opposite=bullEng||morning||soldiers||hammer||marubozuUp||piercing||dragonfly||tweezerBot;
 }
 return best;
}
// ---- Wyckoff: spring/upthrust, SOS/SOW effort, LPS/LPSY, volume climax ----
int WyckoffRead(MqlRates &r[],bool dir,double atr,bool sweep,double lastSH,double lastSL,string &name){
 name="";int pts=0;
 double volAvg=0;int vn=0;for(int i=3;i<23;i++){volAvg+=(double)r[i].tick_volume;vn++;}
 if(vn>0)volAvg/=vn;
 double vol0=(double)r[0].tick_volume,vol1=(double)r[1].tick_volume;
 bool effort=volAvg>0&&(vol0>=1.6*volAvg||vol1>=1.6*volAvg);
 if(sweep&&effort){pts=2;name=dir?"Wyckoff spring+volume-climax":"Wyckoff upthrust+volume-climax";}
 else if(sweep){pts=1;name=dir?"Wyckoff spring":"Wyckoff upthrust";}
 // LPS: pullback holds above prior swing low on contracting volume; LPSY mirror
 if(dir&&r[0].low>lastSL&&r[0].close>r[0].open&&volAvg>0&&vol0<volAvg){if(pts<1){pts=1;name="Wyckoff LPS";}}
 if(!dir&&r[0].high<lastSH&&r[0].close<r[0].open&&volAvg>0&&vol0<volAvg){if(pts<1){pts=1;name="Wyckoff LPSY";}}
 // SOS/SOW: wide spread closing at extreme with effort
 double rng0=r[0].high-r[0].low;
 if(rng0>=1.2*atr&&effort){
  if(dir&&r[0].close>=r[0].high-0.15*rng0){pts=MathMax(pts,2);name="Wyckoff SOS";}
  if(!dir&&r[0].close<=r[0].low+0.15*rng0){pts=MathMax(pts,2);name="Wyckoff SOW";}
 }
 return pts;
}
// ---- Market profile: POC + 70% value area from closed-candle closes ----
int ProfileRead(MqlRates &r[],bool dir,double mid,double atr,string &name,double &poc){
 name="";poc=0;int bins=24;double hi=-DBL_MAX,lo=DBL_MAX;
 for(int i=0;i<60;i++){hi=MathMax(hi,r[i].close);lo=MathMin(lo,r[i].close);}
 if(hi<=lo)return 0;double step=(hi-lo)/bins;int cnt[];ArrayResize(cnt,bins);ArrayInitialize(cnt,0);
 for(int i=0;i<60;i++){int b=(int)((r[i].close-lo)/step);if(b>=bins)b=bins-1;if(b<0)b=0;cnt[b]++;}
 int pocBin=0;for(int b=1;b<bins;b++)if(cnt[b]>cnt[pocBin])pocBin=b;
 poc=lo+(pocBin+0.5)*step;
 int loBin=pocBin,hiBin=pocBin,covered=cnt[pocBin];
 while(covered<42&&(loBin>0||hiBin<bins-1)){
  int down=loBin>0?cnt[loBin-1]:-1,up=hiBin<bins-1?cnt[hiBin+1]:-1;
  if(up>=down){hiBin++;covered+=cnt[hiBin];}else{loBin--;covered+=cnt[loBin];}
 }
 double val=lo+loBin*step,vah=lo+(hiBin+1)*step;
 if(dir&&mid<=val+0.5*atr){name="profile VAL-edge";return 1;}
 if(!dir&&mid>=vah-0.5*atr){name="profile VAH-edge";return 1;}
 if(dir&&poc>mid+atr){name="profile POC-magnet";return 1;}
 if(!dir&&poc<mid-atr){name="profile POC-magnet";return 1;}
 return 0;
}
// ---- Pair-specific playbook: instrument class x regime picks the tactic ----
string PairPlaybook(string sym,double atr,double rangeW,double netMove,bool &ranging,int &extraThreshold){
 string u=sym;StringToUpper(u);ranging=(rangeW<5.0*atr&&netMove<2.0*atr);extraThreshold=0;
 string cls="FX-major";
 if(StringFind(u,"XAU")>=0||StringFind(u,"GOLD")>=0){cls="gold";extraThreshold=1;}
 else if(StringFind(u,"XAG")>=0||StringFind(u,"SILVER")>=0)cls="silver";
 else if(StringFind(u,"BTC")>=0||StringFind(u,"ETH")>=0||StringFind(u,"CRYPTO")>=0){cls="crypto";extraThreshold=1;}
 else if(StringFind(u,"OIL")>=0||StringFind(u,"BRENT")>=0||StringFind(u,"WTI")>=0)cls="energy";
 else if(StringFind(u,"US30")>=0||StringFind(u,"US500")>=0||StringFind(u,"USTEC")>=0||StringFind(u,"NAS")>=0||StringFind(u,"SPX")>=0||StringFind(u,"DAX")>=0||StringFind(u,"INDEX")>=0)cls="index";
 else if(StringFind(u,"JPY")>=0)cls="JPY-cross";
 else if(StringFind(u,"SEK")>=0||StringFind(u,"NOK")>=0||StringFind(u,"DKK")>=0||StringFind(u,"PLN")>=0||StringFind(u,"HUF")>=0||StringFind(u,"ZAR")>=0||StringFind(u,"MXN")>=0||StringFind(u,"TRY")>=0){cls="exotic";extraThreshold=2;}
 else if(StringFind(u,"EUR")<0&&StringFind(u,"USD")<0&&StringFind(u,"GBP")<0)cls="FX-minor";
 string tactic=ranging?"range-edge reversal (spring/POI/Homma)":"trend continuation (BOS/POI retest)";
 if(cls=="gold")tactic=ranging?"gold killzone sweep-reversal":"gold displacement continuation";
 if(cls=="crypto")tactic="crypto liquidity-draw only, strict spread";
 if(cls=="exotic")tactic="exotic strict-confluence only";
 return cls+" "+tactic;
}

// Unified SMC/ICT concept engine (no indicators): HTF structure bias is gated
// separately; here BOS/CHOCH + displacement + FVG/CE + order block/breaker/
// mitigation + liquidity sweep/inducement/equal pools + premium-discount/OTE
// + killzone are scored. Entry needs structure shift + displacement + >=2
// further confluences. SL beyond sweep/OB, TP opposing liquidity or 2R.
bool FindSmcIctSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar,bool requireKillzone){
 MqlRates r[];if(!ClosedRates(sym,tf,r,90)){why="SMC/ICT insufficient closed candles";return false;}
 double atr=AtrClosed(sym,tf);if(!Finite(atr)||atr<=0){why="SMC/ICT candle range unavailable";return false;}
 MqlTick q;if(!SymbolInfoTick(sym,q)||q.bid<=0||q.ask<=q.bid||!QuoteFresh(sym,q)){why="SMC/ICT missing/stale quote";return false;}
 double mid=(q.bid+q.ask)/2.0,spread=q.ask-q.bid;
 // No early spread-vs-M5-ATR gate: it double-counted spread against the
 // locked guards that already bind every opening route (spreadRatio<=1.5
 // in Scan/Place/PlacePoiLimit and forex-gate cost_R=spread/SL<=0.10).
 // Gate-funnel replay 2026-12-29 (119,700 session M5 evals, 15 symbols,
 // typical live spreads): spread>0.20*ATR was first-fail on 52.2% of
 // evals (EURUSD 86.5%, NZDUSD 98.9%, XAUUSD 0%) and sole blocker on 603
 // evals/323 episodes that passed every other trigger gate, 89 of them
 // with cost_R<=0.10 — normal Deriv FX spread vs a small M5 ATR, not an
 // abnormal spread. Abnormal spread is still cancelled by spreadRatio;
 // expensive spread vs the actual stop is still cancelled by cost_R.
 // dealing range + swings (confirmed pivots, closed candles only)
 double rangeHi=-DBL_MAX,rangeLo=DBL_MAX;for(int i=0;i<40;i++){rangeHi=MathMax(rangeHi,r[i].high);rangeLo=MathMin(rangeLo,r[i].low);}
 double eq=(rangeHi+rangeLo)/2.0;
 double lastSH=0,prevSH=0,lastSL=0,prevSL=0;int shIdx=-1,slIdx=-1;
 for(int i=38;i>=3;i--){
  if(r[i].high>r[i-1].high&&r[i].high>r[i-2].high&&r[i].high>r[i+1].high&&r[i].high>r[i+2].high){prevSH=lastSH;lastSH=r[i].high;shIdx=i;}
  if(r[i].low<r[i-1].low&&r[i].low<r[i-2].low&&r[i].low<r[i+1].low&&r[i].low<r[i+2].low){prevSL=lastSL;lastSL=r[i].low;slIdx=i;}
 }
 if(lastSH<=0||lastSL<=0){why="SMC/ICT swing structure not confirmed";return false;}
 // Stateful sequence: displacement BOS/CHOCH within last 18 closed M5
 // (90 min armed window), level = swing formed BEFORE the displacement
 // candle (a swing created by the displacement itself can never be broken
 // by it — that self-reference made BOS near-impossible after pullback).
 int dispIdx=-1;bool dir=false,bos=false,choch=false;
 for(int i=0;i<=17;i++){
  double body=MathAbs(r[i].close-r[i].open);if(body<0.70*atr)continue;
  double lvlSH=(shIdx>i?lastSH:prevSH),lvlSL=(slIdx>i?lastSL:prevSL);
  if(lvlSH<=0&&lvlSL<=0)continue;
  bool up=lvlSH>0&&r[i].close>r[i].open&&r[i].close>lvlSH+0.05*atr;
  bool down=lvlSL>0&&r[i].close<r[i].open&&r[i].close<lvlSL-0.05*atr;
  if(up||down){dispIdx=i;dir=up;bos=true;
   choch=up?(prevSH>0&&lastSH<prevSH):(prevSL>0&&lastSL>prevSL);break;}
 }
 if(dispIdx<0){why="SMC/ICT waiting BOS/CHOCH displacement through swing";return false;}
 bull=dir;int score=3;string detail=(choch?"CHOCH":"BOS")+" displacement";
 bool hh=prevSH>0&&lastSH>prevSH,hl=prevSL>0&&lastSL>prevSL,lh=prevSH>0&&lastSH<prevSH,ll=prevSL>0&&lastSL<prevSL;
 bool structAligned=dir?(hh&&hl):(lh&&ll);
 if(structAligned){score+=2;detail+=dir?" HH/HL":" LH/LL";}
 // wick rejection: recent candle long wick against direction, close back in direction (wick-off)
 bool wickReject=false;
 for(int i=0;i<=17;i++){double rng=r[i].high-r[i].low;if(rng<0.5*atr)continue;
  double lowerWick=MathMin(r[i].open,r[i].close)-r[i].low;
  double upperWick=r[i].high-MathMax(r[i].open,r[i].close);
  if(dir&&lowerWick>=0.45*rng&&r[i].close>r[i].open)wickReject=true;
  if(!dir&&upperWick>=0.45*rng&&r[i].close<r[i].open)wickReject=true;}
 if(wickReject){score+=2;detail+=" wick-rejection";}
 // FVG recent same direction + price mitigating CE
 bool fvg=false;double fvgLo=0,fvgHi=0;
 for(int i=0;i<=FVG_MAX_AGE&&i<80;i++){
  if(dir&&r[i].low>r[i+2].high){fvg=true;fvgLo=r[i+2].high;fvgHi=r[i].low;break;}
  if(!dir&&r[i].high<r[i+2].low){fvg=true;fvgLo=r[i].high;fvgHi=r[i+2].low;break;}
 }
 bool fvgMit=fvg&&mid>=fvgLo-0.3*atr&&mid<=fvgHi+0.3*atr;
 if(fvg){score+=fvgMit?2:1;detail+=" FVG"+(fvgMit?"/CE-mitigation":"");}
 // order block: last opposite candle before displacement; breaker if violated+retested
 double obExtreme=dir?DBL_MAX:0,obEdge=0;bool ob=false,breaker=false;
 for(int i=dispIdx+1;i<=dispIdx+10&&i<80;i++){
  if(dir&&r[i].close<r[i].open){ob=true;obExtreme=r[i].low;obEdge=r[i].high;break;}
  if(!dir&&r[i].close>r[i].open){ob=true;obExtreme=r[i].high;obEdge=r[i].low;break;}
 }
 if(ob){bool nearOb=dir?(mid<=obEdge+0.5*atr&&mid>=obExtreme-0.2*atr):(mid>=obEdge-0.5*atr&&mid<=obExtreme+0.2*atr);
  breaker=dir?(r[0].low<obExtreme&&r[0].close>obExtreme):(r[0].high>obExtreme&&r[0].close<obExtreme);
  if(nearOb||breaker){score+=2;detail+=breaker?" breaker/mitigation":" order-block retest";}else{score+=1;detail+=" order-block";}}
 // liquidity sweep / inducement / equal pools
 bool sweep=false;double sweepExtreme=dir?DBL_MAX:0;
 for(int i=dispIdx;i<=36;i++){ // sweep at/before BOS in time (series: higher index = older)
  if(dir&&r[i].low<lastSL&&r[i].close>lastSL){sweep=true;sweepExtreme=MathMin(sweepExtreme,r[i].low);}
  if(!dir&&r[i].high>lastSH&&r[i].close<lastSH){sweep=true;sweepExtreme=MathMax(sweepExtreme,r[i].high);}
 }
 bool equalPool=false;
 for(int i=3;i<=25&&!equalPool;i++)for(int j=i+1;j<=30;j++){
  if(dir&&MathAbs(r[i].low-r[j].low)<=0.15*atr)equalPool=true;
  if(!dir&&MathAbs(r[i].high-r[j].high)<=0.15*atr)equalPool=true;
 }
 if(sweep){score+=2;detail+=" liquidity-sweep/inducement";}
 if(equalPool){score+=1;detail+=" equal-pool";}
 // premium/discount + OTE of impulse leg (swing to displacement extreme)
 bool pd=dir?mid<eq:mid>eq;
 double legHi=rangeHi,legLo=rangeLo,leg=legHi-legLo;
 double oteLo=dir?legHi-0.79*leg:legLo+0.62*leg,oteHi=dir?legHi-0.62*leg:legLo+0.79*leg;
 bool ote=leg>0&&mid>=oteLo&&mid<=oteHi;
 if(pd){score+=1;detail+=dir?" discount":" premium";}
 if(ote){score+=1;detail+=" OTE";}
 bool kz=IsKillzone(TimeGMT());
 if(kz){score+=1;detail+=" killzone";}
 if(requireKillzone&&!kz){why="ICT Silver Bullet outside killzone ("+detail+")";return false;}
 // Ultra layers: Homma candlesticks + Wyckoff + market profile + pair playbook
 string hommaName;bool hommaOpposite=false;
 int homma=HommaRead(r,dir,atr,hommaName,hommaOpposite);
 if(homma>0){score+=homma;detail+=" "+hommaName;}
 string wyckName;int wyck=WyckoffRead(r,dir,atr,sweep,lastSH,lastSL,wyckName);
 if(wyck>0){score+=wyck;detail+=" "+wyckName;}
 string profName;double poc=0;int prof=ProfileRead(r,dir,mid,atr,profName,poc);
 if(prof>0){score+=prof;detail+=" "+profName;}
 double netMove=MathAbs(r[0].close-r[19].open);bool ranging=false;int extraThresh=0;
 string playbook=PairPlaybook(sym,atr,rangeHi-rangeLo,netMove,ranging,extraThresh);
 score+=1;detail+=" playbook["+playbook+"]";
 g_confluenceScore=MathMin(100.0,score*4.3);g_confluenceDetail=detail;
 // Calculative gates: no chase. Price must sit at a POI (FVG CE mitigation or
 // OB/breaker retest) in discount/premium, with sweep or wick rejection, and
 // structure aligned (or CHOCH+sweep reversal). Liquidity draw must pay.
 bool atPoi=fvgMit||breaker||(ob&&(dir?(mid<=obEdge+0.5*atr&&mid>=obExtreme-0.2*atr):(mid>=obEdge-0.5*atr&&mid<=obExtreme+0.2*atr)));
 // Export armed POI for pending-limit / proximity state.
 g_poiSym=sym;g_poiBull=dir;g_poiAtr=atr;g_poiArmedAt=TimeGMT();
 g_poiPrice=fvg?(fvgLo+fvgHi)/2.0:(ob?obEdge:mid);
 double poiInval=dir?MathMin(lastSL,MathMin(ob?obExtreme:DBL_MAX,sweep?sweepExtreme:DBL_MAX))
                    :MathMax(lastSH,MathMax(ob?obExtreme:0,sweep?sweepExtreme:0));
 g_poiSl=dir?poiInval-MathMax(0.18*atr,2.0*spread):poiInval+MathMax(0.18*atr,2.0*spread);
 g_poiTp=dir?rangeHi:rangeLo;
 g_triggerState=atPoi?"RETEST_CONFIRMED":(MathAbs(mid-g_poiPrice)<=0.25*atr?"POI_PROXIMITY":"POI_ARMED");
 if(!atPoi){why="SMC/ICT waiting POI retest (FVG/OB), no chase: "+detail;return false;}
 if(!pd){why="SMC/ICT waiting discount/premium entry: "+detail;return false;}
 if(!sweep&&!wickReject){why="SMC/ICT waiting liquidity sweep or wick rejection: "+detail;return false;}
 if(!structAligned&&!(choch&&sweep)){why="SMC/ICT structure HH/HL LH/LL not aligned: "+detail;return false;}
 if(hommaOpposite){why="Homma opposite pattern vetoes entry: "+detail;return false;}
 if(homma<1&&wyck<1){why="Ultra waiting Homma or Wyckoff confirmation: "+detail;return false;}
 if(ranging&&!sweep&&homma<2){why="Range playbook needs spring/sweep or strong Homma reversal: "+detail;return false;}
 int needScore=12+extraThresh;
 if(score<needScore){why="Ultra confluence "+IntegerToString(score)+"/23 waiting (need "+IntegerToString(needScore)+"): "+detail;return false;}
 // SL beyond invalidation: sweep extreme / OB extreme / swing, buffered
 double inval=dir?MathMin(lastSL,MathMin(ob?obExtreme:DBL_MAX,sweep?sweepExtreme:DBL_MAX))
                 :MathMax(lastSH,MathMax(ob?obExtreme:0,sweep?sweepExtreme:0));
 double buffer=MathMax(0.18*atr,2.0*spread);
 sl=dir?inval-buffer:inval+buffer;signalBar=r[dispIdx].time;
 if(!QuoteSetup(sym,bull,entry,sl,tp,atr,why,signalBar)){why="SMC/ICT entry/stop invalid vs live quote";return false;}
 // TP: opposing liquidity pool if it pays >=2R, else QuoteSetup 2R stands
 double dist=MathAbs(entry-sl);
 double liqTp=dir?rangeHi:rangeLo;
 double drawR=dist>0?MathAbs(liqTp-entry)/dist:0;
 if(drawR<2.0){why="SMC/ICT liquidity draw only "+DoubleToString(drawR,1)+"R, need 2.0R: "+detail;return false;}
 tp=liqTp;detail+=" liquidity-draw "+DoubleToString(drawR,1)+"R";
 why="SMC/ICT "+detail+" score "+IntegerToString(score);
 return true;
}
bool FindSmcSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);}
bool FindWyckoffSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);}
bool FindSupplyDemandSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);}
bool FindBreakoutSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);}
bool FindMeanReversionSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);}
bool FindTrendSetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);}
bool FindLiquiditySetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);}
bool FindStrategySetup(string sym,ENUM_TIMEFRAMES tf,bool &bull,double &entry,double &sl,double &tp,string &why,datetime &signalBar){if(g_strategy=="ict-silver-bullet")return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,true);if(g_strategy=="smc-confluence-1.0.0"||g_strategy=="liquidity-stop-hunts"||g_strategy=="trend-following"||g_strategy=="supply-and-demand"||g_strategy=="breakout-momentum"||g_strategy=="mean-reversion"||g_strategy=="wyckoff-schematics")return FindSmcIctSetup(sym,tf,bull,entry,sl,tp,why,signalBar,false);why="Unsupported managed strategy";return false;}


ENUM_TIMEFRAMES HigherTimeframeFor(const ENUM_TIMEFRAMES timeframe)
{
   if(timeframe==PERIOD_M1)return PERIOD_M5;
   if(timeframe==PERIOD_M5)return PERIOD_M15;
   if(timeframe==PERIOD_M15)return PERIOD_H1;
   if(timeframe==PERIOD_M30)return PERIOD_H4;
   if(timeframe==PERIOD_H1)return PERIOD_H4;
   if(timeframe==PERIOD_H4)return PERIOD_D1;
   if(timeframe==PERIOD_D1)return PERIOD_W1;
   if(timeframe==PERIOD_W1)return PERIOD_MN1;
   return PERIOD_CURRENT;
}

// Every automatic entry needs a separately calculated, closed-candle HTF trend.
// Unknown, mixed, cooling and ranging markets are intentionally non-tradable.
bool ConfirmHigherTimeframeDirection(string sym,ENUM_TIMEFRAMES executionTf,bool bull,string &why)
{
   ENUM_TIMEFRAMES higherTf=HigherTimeframeFor(executionTf);
   if(higherTf==PERIOD_CURRENT){
      why="No higher timeframe exists for this execution timeframe";
      return false;
   }
   MqlRates higher[];
   if(!ClosedRates(sym,higherTf,higher,80)){
      why="Higher-timeframe closed candles are unavailable";
      return false;
   }
   double atr=AtrClosed(sym,higherTf);
   if(!Finite(atr)||atr<=0){
      why="Higher-timeframe candle range is unavailable";
      return false;
   }

   double rangeHigh=-DBL_MAX,rangeLow=DBL_MAX;
   for(int i=0;i<20;i++){
      rangeHigh=MathMax(rangeHigh,higher[i].high);
      rangeLow=MathMin(rangeLow,higher[i].low);
   }
   double netMove=MathAbs(higher[0].close-higher[19].open);
   bool ranging=((rangeHigh-rangeLow)<atr*4.0&&netMove<atr*1.8);
   if(ranging){
      why="Higher timeframe is consolidating/ranging; trend entry withheld";
      return false;
   }

   double previousSwingHigh=0.0,lastSwingHigh=0.0;
   double previousSwingLow=0.0,lastSwingLow=0.0;
   int swingHighCount=0,swingLowCount=0;
   // Series arrays: scan from older confirmed pivots toward the newest confirmed pivot.
   for(int i=40;i>=3;i--){
      bool swingHigh=higher[i].high>higher[i-1].high&&higher[i].high>higher[i-2].high&&
                     higher[i].high>higher[i+1].high&&higher[i].high>higher[i+2].high;
      bool swingLow=higher[i].low<higher[i-1].low&&higher[i].low<higher[i-2].low&&
                    higher[i].low<higher[i+1].low&&higher[i].low<higher[i+2].low;
      if(swingHigh){
         previousSwingHigh=lastSwingHigh;
         lastSwingHigh=higher[i].high;
         swingHighCount++;
      }
      if(swingLow){
         previousSwingLow=lastSwingLow;
         lastSwingLow=higher[i].low;
         swingLowCount++;
      }
   }
   if(swingHighCount<2||swingLowCount<2){
      why="Higher-timeframe swing structure is not confirmed";
      return false;
   }

   bool higherHigh=lastSwingHigh>previousSwingHigh;
   bool higherLow=lastSwingLow>previousSwingLow;
   bool lowerHigh=lastSwingHigh<previousSwingHigh;
   bool lowerLow=lastSwingLow<previousSwingLow;
   bool uptrend=higherHigh&&higherLow&&higher[0].close>lastSwingLow; // HTF bias: HH/HL structure
   bool downtrend=lowerHigh&&lowerLow&&higher[0].close<lastSwingHigh; // HTF bias: LH/LL structure
   if(!uptrend&&!downtrend){
      why="Higher timeframe is mixed/cooling; no directional entry is allowed";
      return false;
   }
   if(bull&&!uptrend){
      why="Higher-timeframe downtrend or structure conflict blocks BUY";
      return false;
   }
   if(!bull&&!downtrend){
      why="Higher-timeframe uptrend or structure conflict blocks SELL";
      return false;
   }
   why=bull?"Higher-timeframe uptrend confirmed BUY direction":"Higher-timeframe downtrend confirmed SELL direction";
   return true;
}

int VolDigits(double step){int d=0;while(d<8&&MathAbs(step-NormalizeDouble(step,d))>1e-9)d++;return d;}
double ObservedCommissionPerLot(string sym){if(!HistorySelect(TimeCurrent()-86400*30,TimeCurrent()))return -1;ulong ids[];double entered[],exited[],charges[];bool hasEntry[],hasExit[],invalid[];int total=HistoryDealsTotal();for(int i=total-1,seen=0;i>=0&&seen<5000;i--,seen++){ulong d=HistoryDealGetTicket(i);if(!d||HistoryDealGetString(d,DEAL_SYMBOL)!=sym||(ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic)continue;long e=HistoryDealGetInteger(d,DEAL_ENTRY);if(e!=DEAL_ENTRY_IN&&e!=DEAL_ENTRY_OUT&&e!=DEAL_ENTRY_OUT_BY&&e!=DEAL_ENTRY_INOUT)continue;ulong pid=(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID);if(pid==0)continue;int k=-1;for(int j=0;j<ArraySize(ids);j++)if(ids[j]==pid){k=j;break;}if(k<0){k=ArraySize(ids);ArrayResize(ids,k+1);ArrayResize(entered,k+1);ArrayResize(exited,k+1);ArrayResize(charges,k+1);ArrayResize(hasEntry,k+1);ArrayResize(hasExit,k+1);ArrayResize(invalid,k+1);ids[k]=pid;entered[k]=0;exited[k]=0;charges[k]=0;hasEntry[k]=false;hasExit[k]=false;invalid[k]=false;}double v=HistoryDealGetDouble(d,DEAL_VOLUME),commission=HistoryDealGetDouble(d,DEAL_COMMISSION),fee=HistoryDealGetDouble(d,DEAL_FEE),swap=HistoryDealGetDouble(d,DEAL_SWAP);if(!Finite(v)||v<=0||!Finite(commission)||!Finite(fee)||!Finite(swap)){invalid[k]=true;continue;}if(e==DEAL_ENTRY_IN){hasEntry[k]=true;entered[k]+=v;}else if(e==DEAL_ENTRY_OUT||e==DEAL_ENTRY_OUT_BY){hasExit[k]=true;exited[k]+=v;}else{invalid[k]=true;continue;}charges[k]+=MathAbs(commission)+MathAbs(fee)+MathAbs(swap);}double totalCharges=0,totalEntered=0;int samples=0;for(int k=0;k<ArraySize(ids);k++){if(invalid[k]||!hasEntry[k]||!hasExit[k]||entered[k]<=0||MathAbs(exited[k]-entered[k])>MathMax(0.0000001,entered[k]*0.00001))continue;bool open=false;for(int j=PositionsTotal()-1;j>=0;j--){ulong t=PositionGetTicket(j);if(t>0&&(ulong)PositionGetInteger(POSITION_IDENTIFIER)==ids[k]){open=true;break;}}if(open)continue;if(!Finite(charges[k])||charges[k]<=0)continue;totalCharges+=charges[k];totalEntered+=entered[k];samples++;}return samples>=3&&totalEntered>0&&totalCharges>0?totalCharges/totalEntered:-1;}
bool ManagedClosedPosition(ulong pid){if(pid==0||!HistorySelect(TimeCurrent()-86400*90,TimeCurrent()))return false;double entered=0,exited=0;bool hasEntry=false,hasExit=false;for(int i=HistoryDealsTotal()-1;i>=0;i--){ulong d=HistoryDealGetTicket(i);if(!d||(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID)!=pid)continue;if((ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic)return false;long e=HistoryDealGetInteger(d,DEAL_ENTRY);double v=HistoryDealGetDouble(d,DEAL_VOLUME);if(v<=0||!Finite(v))return false;if(e==DEAL_ENTRY_IN){hasEntry=true;entered+=v;}else if(e==DEAL_ENTRY_OUT||e==DEAL_ENTRY_OUT_BY){hasExit=true;exited+=v;}else if(e==DEAL_ENTRY_INOUT){return false;}}for(int j=PositionsTotal()-1;j>=0;j--){ulong t=PositionGetTicket(j);if(t>0&&(ulong)PositionGetInteger(POSITION_IDENTIFIER)==pid)return false;}return hasEntry&&hasExit&&entered>0&&MathAbs(exited-entered)<=MathMax(0.0000001,entered*0.00001);}
int ReconciledClosedTrades(){if(!HistorySelect(TimeCurrent()-86400*90,TimeCurrent()))return 0;ulong ids[];int count=0;for(int i=HistoryDealsTotal()-1;i>=0;i--){ulong d=HistoryDealGetTicket(i);if(!d||(ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic)continue;ulong pid=(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID);if(!ManagedClosedPosition(pid))continue;bool seen=false;for(int j=0;j<count;j++)if(ids[j]==pid)seen=true;if(!seen){ArrayResize(ids,count+1);ids[count++]=pid;}}return count;}
double ReconciledClosedNet(){if(!HistorySelect(TimeCurrent()-86400*90,TimeCurrent()))return 0;ulong ids[];int count=0;for(int i=HistoryDealsTotal()-1;i>=0;i--){ulong d=HistoryDealGetTicket(i);if(!d||(ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic)continue;ulong pid=(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID);if(!ManagedClosedPosition(pid))continue;bool seen=false;for(int j=0;j<count;j++)if(ids[j]==pid)seen=true;if(!seen){ArrayResize(ids,count+1);ids[count++]=pid;}}double net=0;for(int i=HistoryDealsTotal()-1;i>=0;i--){ulong d=HistoryDealGetTicket(i);if(!d||(ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic)continue;ulong pid=(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID);bool qualifying=false;for(int j=0;j<count;j++)if(ids[j]==pid)qualifying=true;if(qualifying)net+=HistoryDealGetDouble(d,DEAL_PROFIT)+HistoryDealGetDouble(d,DEAL_COMMISSION)+HistoryDealGetDouble(d,DEAL_SWAP)+HistoryDealGetDouble(d,DEAL_FEE);}return net;}
bool ScalingEligible(){return g_scalingEnabled&&AccountIdentityMatches()&&ReconciledClosedTrades()>=g_scalingMinClosedTrades&&ReconciledClosedNet()>0&&RiskDayOK();}
double VerifiedCommissionPerLot(string sym){if(InpCostModel=="CONFIGURED_ROUND_TURN"||InpCostModel=="CONFIGURED_PER_SIDE"){if(!Finite(InpCommissionPerLot)||InpCommissionPerLot<=0||StringLen(Trim(InpCostEvidence))<8)return -1;return InpCostModel=="CONFIGURED_PER_SIDE"?2.0*InpCommissionPerLot:InpCommissionPerLot;}if(InpCostModel=="ZERO_COMMISSION_SPREAD_ONLY"){if(!Finite(InpCommissionPerLot)||InpCommissionPerLot!=0.0||StringLen(Trim(InpCostEvidence))<8)return -1;return 0.0;}if(InpCostModel=="OBSERVED_ROUND_TURN"){double observed=ObservedCommissionPerLot(sym);if(observed>0)return observed;
   // The fallback is a USD-denominated allowance. On a non-USD account
   // (cent USC, NGN, EUR...) applying it as account currency understates
   // or overstates cost by the FX/cent factor: fail closed instead.
   if(AccountInfoString(ACCOUNT_CURRENCY)!="USD")return -1;
   return (Finite(InpFallbackCommissionPerLot)&&InpFallbackCommissionPerLot>0)?InpFallbackCommissionPerLot:-1;}return -1;}
// One-night adverse swap allowance per lot, in account currency, from
// terminal specs. Positive (paid-to-hold) swap is never credited.
// Unknown swap mode / non-finite spec fails closed (-1).
double SwapCostPerLot(string sym,bool bull){
   long mode=SymbolInfoInteger(sym,SYMBOL_SWAP_MODE);
   if(mode==SYMBOL_SWAP_MODE_DISABLED)return 0.0;
   double value=bull?SymbolInfoDouble(sym,SYMBOL_SWAP_LONG):SymbolInfoDouble(sym,SYMBOL_SWAP_SHORT);
   if(!Finite(value))return -1;
   if(value>=0)return 0.0;
   double adverse=-value;
   long tripleDay=SymbolInfoInteger(sym,SYMBOL_SWAP_ROLLOVER3DAYS);
   MqlDateTime now;TimeToStruct(TimeTradeServer(),now);
   if(tripleDay>=0&&tripleDay<=6&&now.day_of_week==tripleDay)adverse*=3.0;
   if(mode==SYMBOL_SWAP_MODE_POINTS){
      double point=SymbolInfoDouble(sym,SYMBOL_POINT);
      if(point<=0)return -1;
      double dist=adverse*point,converted=0;
      MqlTick q;if(!SymbolInfoTick(sym,q)||q.bid<=0)return -1;
      // Value of an adverse move of dist from bid, account currency/lot.
      if(!OrderCalcProfit(bull?ORDER_TYPE_BUY:ORDER_TYPE_SELL,sym,1.0,
            bull?q.ask:q.bid,bull?q.ask-dist:q.bid+dist,converted)||
         !Finite(converted)||converted>=0)return -1;
      return MathAbs(converted);
   }
   if(mode==SYMBOL_SWAP_MODE_CURRENCY_DEPOSIT)return adverse;
   // Currency-of-symbol/margin swap needs an FX conversion the terminal
   // does not publish here; only exact account-currency match is safe.
   if((mode==SYMBOL_SWAP_MODE_CURRENCY_SYMBOL||mode==SYMBOL_SWAP_MODE_CURRENCY_MARGIN)&&
      SymbolInfoString(sym,SYMBOL_CURRENCY_PROFIT)==AccountInfoString(ACCOUNT_CURRENCY))
      return adverse;
   return -1;
}
bool CostConfigurationValid(){if(InpCostModel=="OBSERVED_ROUND_TURN")return InpCommissionPerLot==0.0&&StringLen(Trim(InpCostEvidence))==0;if(InpCostModel=="ZERO_COMMISSION_SPREAD_ONLY")return Finite(InpCommissionPerLot)&&InpCommissionPerLot==0.0&&StringLen(Trim(InpCostEvidence))>=8;if(InpCostModel=="CONFIGURED_ROUND_TURN"||InpCostModel=="CONFIGURED_PER_SIDE")return Finite(InpCommissionPerLot)&&InpCommissionPerLot>0&&StringLen(Trim(InpCostEvidence))>=8;return false;}
bool PhoneTradeOutcomeUnresolved(){
   return g_sigExecutionState=="SUBMISSION_INTENT"||
          g_sigExecutionState=="SUBMISSION_UNKNOWN"||
          g_sigExecutionState=="UNKNOWN_REQUIRES_RECONCILIATION"||
          g_sigExecutionState=="ORDER_SUBMITTED"||
          g_sigExecutionState=="PARTIALLY_FILLED"||
          g_sigExecutionState=="FILLED"||
          g_sigExecutionState=="FILLED_POSITION_NOT_FOUND"||
          g_sigExecutionState=="POSITION_RECONCILED_SLTP_UNVERIFIED"||
          g_sigExecutionState=="POSITION_SL_MODIFY_INTENT";
}


bool SessionAllowed(){
   if(!InpSessionFilterEnabled)return true;
   MqlDateTime st;TimeToStruct(TimeCurrent(),st);
   int h=st.hour,start=InpSessionStartHour,end=InpSessionEndHour;
   if(start==end)return true;
   if(start<end)return h>=start&&h<end;
   return h>=start||h<end;
}
double SignalConfidence(string sym,ENUM_TIMEFRAMES tf,bool bull,double entry,double sl,double tp){
   double score=35.0+g_confluenceScore*0.5; // SMC/ICT confluence score
   string why;
   if(ConfirmHigherTimeframeDirection(sym,tf,bull,why))score+=10.0;
   if(entry>0&&sl>0&&tp>0){double risk=MathAbs(entry-sl),reward=MathAbs(tp-entry);
      if(risk>0&&reward>=2.0*risk)score+=5.0;}
   if(IsKillzone(TimeGMT()))score+=3.0;
   return MathMax(0.0,MathMin(100.0,score));
}
// Move SL to breakeven, trail it, or bank part of the profit. Own magic only.
// Breakeven locks entry plus a small offset. Trailing only ever moves SL
// toward profit. Partial close happens once per position (broker spec must
// allow partial closes; volume is rounded down to the symbol step).
string g_partialDone[];
bool PartialAlreadyDone(ulong ticket){
   string key=(string)ticket;
   for(int i=0;i<ArraySize(g_partialDone);i++)if(g_partialDone[i]==key)return true;
   return false;
}
void MarkPartialDone(ulong ticket){
   int n=ArraySize(g_partialDone);ArrayResize(g_partialDone,n+1);g_partialDone[n]=(string)ticket;
}

// ===== Brain self-knowledge journal (persisted, capped) =====
string BrainClean(string v){StringReplace(v,"|","/");StringReplace(v,"\n"," ");return v;}
void BrainJournalAppend(string sym,string regime,string pattern,double score,string tier,string strategy,string session,string outcomeR,string reason){
   string path="DestinedFX_brain_journal.txt",old="";
   if(FileIsExist(path))ReadJournalRecovered(path,old);
   string line=StringFormat("%I64d|%s|%s|%s|%.1f|%s|%s|%s|%s|%s\n",(long)TimeGMT(),BrainClean(sym),BrainClean(regime),BrainClean(pattern),score,BrainClean(tier),BrainClean(strategy),BrainClean(session),outcomeR,BrainClean(reason));
   string text=old+line; string rows[]; int n=StringSplit(text,'\n',rows);
   if(n>501){text="";for(int i=n-501;i<n;i++)if(rows[i]!="")text+=rows[i]+"\n";}
   AtomicWrite(path,text);
}
double BrainStrategyWeight(string strategy){
   string path="DestinedFX_brain_journal.txt",text="";
   if(!FileIsExist(path)||!ReadJournalRecovered(path,text))return 1.0;
   string rows[];int n=StringSplit(text,'\n',rows);double vals[];int c=0;
   for(int i=0;i<n;i++){string f[];if(StringSplit(rows[i],'|',f)<9)continue;
      if(f[6]!=strategy||f[8]=="")continue;ArrayResize(vals,c+1);vals[c++]=StringToDouble(f[8]);}
   if(c==0)return 1.0;int from=MathMax(0,c-30);double sum=0;int k=0;
   for(int i=from;i<c;i++){sum+=vals[i];k++;}
   double avg=k>0?sum/k:0;
   if(k>=10&&avg<0)return 0.0; // losing combination auto-disabled until demo re-qualification
   return MathMax(0.5,MathMin(1.5,1.0+avg*0.25));
}
void BrainJournalStats(){
   string path="DestinedFX_brain_journal.txt",text="";
   g_journalTrades=0;g_journalWinRate=-1;g_journalExpectancy=0;g_journalBest="UNAVAILABLE";
   if(!FileIsExist(path)||!ReadJournalRecovered(path,text))return;
   string rows[];int n=StringSplit(text,'\n',rows);int wins=0;double sum=0;
   string names[];double sums[];int counts[];
   for(int i=0;i<n;i++){string f[];if(StringSplit(rows[i],'|',f)<9||f[8]=="")continue;
      double r=StringToDouble(f[8]);g_journalTrades++;sum+=r;if(r>0)wins++;
      int idx=-1;for(int j=0;j<ArraySize(names);j++)if(names[j]==f[6])idx=j;
      if(idx<0){idx=ArraySize(names);ArrayResize(names,idx+1);ArrayResize(sums,idx+1);ArrayResize(counts,idx+1);names[idx]=f[6];sums[idx]=0;counts[idx]=0;}
      sums[idx]+=r;counts[idx]++;}
   if(g_journalTrades>0){g_journalWinRate=100.0*wins/g_journalTrades;g_journalExpectancy=sum/g_journalTrades;}
   double best=-1e9;for(int j=0;j<ArraySize(names);j++){double e=counts[j]>0?sums[j]/counts[j]:-1e9;
      if(e>best){best=e;g_journalBest=names[j]+" ("+DoubleToString(e,2)+"R)";}}
}
void BrainRecordClose(string sym,double profitR,string reason){
   g_lastCloseReason=reason;g_brainState="Closed-Rescanning";
   datetime now=TimeCurrent();g_cooldownUntil=now+(300-(now%300))+1; // 1 closed M5 candle + rescan
   if(profitR<0){g_lossBlockSym=sym;g_lossBlockUntil=now+BRAIN_LOSS_BLOCK_SEC;}
   MqlDateTime x;TimeToStruct(TimeGMT(),x);
   string session=(x.hour>=8&&x.hour<12)?"London":((x.hour>=13&&x.hour<17)?"New York":"Off-session");
   BrainJournalAppend(sym,g_brainRegime,g_brainPattern,g_focusScore,g_focusTier,g_strategy,session,DoubleToString(profitR,3),reason);
   PrintFormat("BRAIN_CLOSE %s R=%.2f %s",sym,profitR,reason);
}
void ManageOpenPositions(){
   if(!MQLInfoInteger(MQL_TRADE_ALLOWED))return;
   if(!RiskDayOK())return;
   double point=SymbolInfoDouble(_Symbol,SYMBOL_POINT);
   for(int i=PositionsTotal()-1;i>=0;i--){
      ulong ticket=PositionGetTicket(i);
      if(ticket==0)continue;
      if((ulong)PositionGetInteger(POSITION_MAGIC)!=(ulong)InpMagic)continue;
      string sym=PositionGetString(POSITION_SYMBOL);
      double openPrice=PositionGetDouble(POSITION_PRICE_OPEN);
      double sl=PositionGetDouble(POSITION_SL);
      double tp=PositionGetDouble(POSITION_TP);
      double vol=PositionGetDouble(POSITION_VOLUME);
      long ptype=PositionGetInteger(POSITION_TYPE);
      bool isBuy=(ptype==POSITION_TYPE_BUY);
      MqlTick q;if(!SymbolInfoTick(sym,q))continue;
      double cur=isBuy?q.bid:q.ask;
      if(sl<=0)continue;
      string riskKey="DFX_RISK_"+(string)ticket;
      double riskDist=GlobalVariableCheck(riskKey)?GlobalVariableGet(riskKey):0;
      if(riskDist<=0){riskDist=MathAbs(openPrice-sl);
         bool slBeyondBe=isBuy?sl>=openPrice:sl<=openPrice;
         if(slBeyondBe&&tp>0)riskDist=MathAbs(tp-openPrice)/2.0; // original 2R target
         if(riskDist>0){GlobalVariableSet(riskKey,riskDist);GlobalVariablesFlush();}}
      if(riskDist<=0)continue;
      double profitR=(isBuy?(cur-openPrice):(openPrice-cur))/riskDist; // signed: loss never triggers BE/partial/trail
      // HTF Demo test plan (HTF_PARTIAL_BE_1R): +1R partial 50% + BE
      // only; NO Plan C, rotation, trail or session truncation.
      // Identified by registered global var or order comment (restart).
      if(GlobalVariableCheck("DFX_HTF_"+(string)ticket)||
         PositionGetString(POSITION_COMMENT)=="DFX HTF DEMO"){
         if(profitR>=1.0&&!PartialAlreadyDone(ticket)){
            double mStep=SymbolInfoDouble(sym,SYMBOL_VOLUME_STEP);
            double mMin=SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN);
            double want=vol*0.5; if(mStep>0)want=MathFloor(want/mStep)*mStep;
            if(want>=mMin&&want<vol)trade.PositionClosePartial(ticket,want);
            double be=NormalizeDouble(openPrice,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));
            bool better=isBuy?be>sl:be<sl;
            if(better&&trade.PositionModify(ticket,be,tp))
               g_lastReason="HTF plan HTF_PARTIAL_BE_1R applied ticket "+(string)ticket+" at +1R: partial/BE";
            MarkPartialDone(ticket);
         }
         continue;
      }
      // Ultra rotation: bank winners, cut invalidated losers, exit stagnation,
      // then Scan picks the next best pair (close winning -> open another).
      {
       datetime openedAt=(datetime)PositionGetInteger(POSITION_TIME);
       long ageSec=openedAt>0?(long)(TimeCurrent()-openedAt):0;
       MqlRates mr[];ArraySetAsSeries(mr,true);
       bool oppDisp=false,stall=false;
       if(CopyRates(sym,PERIOD_M5,1,3,mr)>=3){
        double mAtr=AtrClosed(sym,PERIOD_M5);
        if(Finite(mAtr)&&mAtr>0){
         double mb=MathAbs(mr[0].close-mr[0].open);
         oppDisp=mb>=0.8*mAtr&&(isBuy?mr[0].close<mr[0].open:mr[0].close>mr[0].open);
         double lw=MathMin(mr[0].open,mr[0].close)-mr[0].low,uw=mr[0].high-MathMax(mr[0].open,mr[0].close);
         double mrng=mr[0].high-mr[0].low;
         stall=mrng>0&&(isBuy?uw>=0.5*mrng:lw>=0.5*mrng);
        }
       }
       // Brain lifecycle: MAE/MFE, invalidation, destination, news, time/session stops.
       {string mk="DFX_MFE_"+(string)ticket,nk="DFX_MAE_"+(string)ticket;
        if(!GlobalVariableCheck(mk)||profitR>GlobalVariableGet(mk))GlobalVariableSet(mk,profitR);
        if(!GlobalVariableCheck(nk)||profitR<GlobalVariableGet(nk))GlobalVariableSet(nk,profitR);}
       bool brainInvalid=(g_tradeInval>0&&(isBuy?cur<g_tradeInval:cur>g_tradeInval))||(profitR<0&&oppDisp);
       bool brainDest=(g_tradeDest>0&&(isBuy?cur>=g_tradeDest:cur<=g_tradeDest));
       MqlDateTime gx;TimeToStruct(TimeGMT(),gx);
       bool brainNews=!NewsClear(sym)&&MathAbs(profitR)<0.25;
       string rotateWhy="";
       if(brainInvalid)rotateWhy="Invalidation close: structure/POI broken at "+DoubleToString(profitR,2)+"R";
       else if(brainDest)rotateWhy="Destination close: draw on liquidity reached at "+DoubleToString(profitR,2)+"R";
       else if(brainNews)rotateWhy="News protection close near breakeven";
       else if(ageSec>=BRAIN_TIME_STOP_M5*300&&MathAbs(profitR)<0.25)rotateWhy="Time stop: no progress in 12 M5 candles";
       else if(gx.hour>=17&&profitR<0.25)rotateWhy="Session-end close without progress";
       else if(profitR>=2.0)rotateWhy="Winner banked at "+DoubleToString(profitR,2)+"R; scanning next best pair";
       else if(profitR>=1.2&&(oppDisp||stall))rotateWhy="Winner protected at "+DoubleToString(profitR,2)+"R on Homma stall/rejection; scanning next best pair";
       else if(profitR<=-0.75&&oppDisp)rotateWhy="Invalidated: opposite displacement at "+DoubleToString(profitR,2)+"R; cut before full stop";
       else if(ageSec>=2700&&MathAbs(profitR)<0.25)rotateWhy="Stagnation exit after 45min flat; capital rotated to next best pair";
       if(rotateWhy!=""&&trade.PositionClose(ticket)){g_lastReason=rotateWhy+" ("+sym+" ticket "+(string)ticket+")";BrainRecordClose(sym,profitR,rotateWhy);continue;}
      }
      double symPoint=SymbolInfoDouble(sym,SYMBOL_POINT);
      if(symPoint<=0)symPoint=point;
      double minStop=(double)SymbolInfoInteger(sym,SYMBOL_TRADE_STOPS_LEVEL)*symPoint;
      // Breakeven first: once price moved enough, protect the entry.
      if(InpUseBreakeven&&profitR>=InpBreakevenTriggerR){
         double be=isBuy?openPrice+InpBreakevenOffsetPoints*symPoint:openPrice-InpBreakevenOffsetPoints*symPoint;
         bool better=isBuy?(sl<openPrice&&be>sl):(sl>openPrice&&be<sl);
         if(better){
            if(isBuy&&be>=cur-minStop)be=cur-minStop;
            if(!isBuy&&be<=cur+minStop)be=cur+minStop;
            be=NormalizeDouble(be,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));
            if(be>0&&trade.PositionModify(ticket,be,tp)){g_lastReason="Breakeven applied to position "+(string)ticket+": "+DoubleToString(be,5);continue;}
         }
      }
      // Partial close once, at the configured R multiple.
      if(InpUsePartialClose&&profitR>=InpPartialTriggerR&&!PartialAlreadyDone(ticket)){
         double step=SymbolInfoDouble(sym,SYMBOL_VOLUME_STEP);
         double minLot=SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN);
         double want=vol*InpPartialClosePercent/100.0;
         if(step>0)want=MathFloor(want/step)*step;
         if(want>=minLot&&want<vol){
            if(trade.PositionClosePartial(ticket,want)){
               MarkPartialDone(ticket);
               g_lastReason="Partial close applied to position "+(string)ticket+": "+DoubleToString(want,2)+" lots";
               continue;
            }
         }
      }
      // Trailing stop: only ever in the profit direction.
      if(InpUseTrailingStop&&profitR>=InpTrailTriggerR){
         double trailDist=riskDist*InpTrailDistanceR;
         double candidate=isBuy?cur-trailDist:cur+trailDist;
         // Brain: trail behind M15 swing structure, not fixed pips.
         {MqlRates sw[];if(ClosedRates(sym,PERIOD_M15,sw,30)){
            double swing=isBuy?DBL_MAX:0;
            for(int k=3;k<25;k++){
               if(isBuy&&sw[k].low<sw[k-1].low&&sw[k].low<sw[k+1].low)swing=MathMin(swing,sw[k].low);
               if(!isBuy&&sw[k].high>sw[k-1].high&&sw[k].high>sw[k+1].high)swing=MathMax(swing,sw[k].high);}
            if(isBuy&&swing<DBL_MAX)candidate=MathMax(candidate,swing);
            if(!isBuy&&swing>0)candidate=MathMin(candidate,swing);}}
         if(profitR>=2.0){double lock=isBuy?openPrice+0.5*riskDist:openPrice-0.5*riskDist;candidate=isBuy?MathMax(candidate,lock):MathMin(candidate,lock);}
         bool better=isBuy?candidate>sl+symPoint:candidate<sl-symPoint;
         if(better){
            if(isBuy&&candidate>=cur-minStop)candidate=cur-minStop;
            if(!isBuy&&candidate<=cur+minStop)candidate=cur+minStop;
            candidate=NormalizeDouble(candidate,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));
            if(candidate>0&&trade.PositionModify(ticket,candidate,tp))
               g_lastReason="Trailing stop moved on position "+(string)ticket+": "+DoubleToString(candidate,5);
         }
      }
   }
}
// ===== FOREX GATE MIRROR (bridge/forex_rules.py, locked spec) =====
// Bridge gate is the decision of record; this mirror re-checks at the
// terminal because quotes/account move before execution. Fail closed:
// risk <=0.5%, daily lock <=1% (RiskDayOK), cost_R<=0.10, RR>=2,
// quote age <=10s, stop/freeze levels, 20% free-margin buffer,
// max 2 open, no same-direction correlated exposure.
string ForexClusterKey(string sym){
   string u=sym; StringToUpper(u);
   if(StringFind(u,"XAU")==0||StringFind(u,"XAG")==0)return "METAL";
   if(StringFind(u,"BTC")==0||StringFind(u,"ETH")==0)return "CRYPTO";
   if(StringFind(u,"US30")>=0||StringFind(u,"US100")>=0||StringFind(u,"USTEC")>=0||
      StringFind(u,"SPX")>=0||StringFind(u,"WS30")>=0)return "INDEX";
   return u;
}
bool ForexCorrelated(string a,string b){
   string ka=ForexClusterKey(a),kb=ForexClusterKey(b);
   if(ka==kb&&(ka=="METAL"||ka=="CRYPTO"||ka=="INDEX"))return true;
   string ua=a,ub=b; StringToUpper(ua); StringToUpper(ub);
   if(StringLen(ua)>=6&&StringLen(ub)>=6){
      string a1=StringSubstr(ua,0,3),a2=StringSubstr(ua,3,3);
      string b1=StringSubstr(ub,0,3),b2=StringSubstr(ub,3,3);
      if(a1==b1||a1==b2||a2==b1||a2==b2)return true;
   }
   return ua==ub;
}
bool ForexGateMirror(string sym,bool bull,double entry,double sl,double tp,
                     double riskPct,double vol,string &why){
   why="";
   if(!Finite(riskPct)||riskPct<=0||riskPct>0.5){
      why="Forex gate: risk "+DoubleToString(riskPct,2)+"% exceeds locked 0.5% cap; no order sent";return false;}
   if(!Finite(g_dailyLossPercent)||g_dailyLossPercent<=0||g_dailyLossPercent>1.0){
      why="Forex gate: daily lock config exceeds locked 1%; no order sent";return false;}
   MqlTick q;
   if(!SymbolInfoTick(sym,q)||q.bid<=0||q.ask<=q.bid){
      why="Forex gate: no valid quote for "+sym+"; no order sent";return false;}
   long age=(long)TimeCurrent()-(long)q.time;
   if(q.time<=0||age<0||age>10){
      why="Forex gate: quote stale ("+IntegerToString(age)+"s > 10s) for "+sym+"; no order sent";return false;}
   double stopDist=MathAbs(entry-sl),targetDist=MathAbs(tp-entry);
   if(stopDist<=0||targetDist<=0){why="Forex gate: invalid SL/TP distance; no order sent";return false;}
   double costR=(q.ask-q.bid)/stopDist;
   if(costR>0.10){
      why="Forex gate: spread cost "+DoubleToString(costR,3)+"R exceeds 0.10R limit on "+sym+"; wait for spread to normalise, no order sent";return false;}
   double rr=targetDist/stopDist;
   if(rr<2.0){
      why="Forex gate: reward-to-risk "+DoubleToString(rr,2)+" below locked minimum 2.0; no order sent";return false;}
   double point=SymbolInfoDouble(sym,SYMBOL_POINT);
   long stops=(long)SymbolInfoInteger(sym,SYMBOL_TRADE_STOPS_LEVEL);
   long freeze=(long)SymbolInfoInteger(sym,SYMBOL_TRADE_FREEZE_LEVEL);
   if(point<=0){why="Forex gate: invalid symbol point; no order sent";return false;}
   if(stopDist<stops*point||targetDist<stops*point){
      why="Forex gate: SL/TP inside broker stop level; no order sent";return false;}
   double mid=(q.bid+q.ask)/2.0;
   if(freeze>0&&MathMin(MathAbs(mid-sl),MathAbs(mid-tp))<freeze*point){
      why="Forex gate: SL/TP inside broker freeze level; no order sent";return false;}
   if(PositionsTotal()>=2){
      why="Forex gate: maximum 2 concurrent trades already open; no order sent";return false;}
   for(int i=PositionsTotal()-1;i>=0;i--){
      ulong t=PositionGetTicket(i); if(!t)continue;
      bool posBull=PositionGetInteger(POSITION_TYPE)==POSITION_TYPE_BUY;
      if(posBull==bull&&ForexCorrelated(sym,PositionGetString(POSITION_SYMBOL))){
         why="Forex gate: same-direction correlated trade already open ("+
             PositionGetString(POSITION_SYMBOL)+"); no order sent";return false;}
   }
   if(vol>0){
      double vmin=SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN);
      if(vol<vmin){
         why="Forex gate: amount too small for minimum lot "+DoubleToString(vmin,2)+
             " on "+sym+"; increase capital/risk amount within the 0.5% cap, do not force it";return false;}
      double margin=0;
      if(!OrderCalcMargin(bull?ORDER_TYPE_BUY:ORDER_TYPE_SELL,sym,vol,entry,margin)||
         !Finite(margin)||margin<0||AccountInfoDouble(ACCOUNT_MARGIN_FREE)<margin*1.25){
         why="Forex gate: free margin cannot cover margin plus 20% buffer; no order sent";return false;}
   }
   PrintFormat("FOREX_GATE_MIRROR ALLOW %s %s entry=%.5f sl=%.5f tp=%.5f risk=%.2f%% cost_r=%.3f rr=%.2f",
               bull?"BUY":"SELL",sym,entry,sl,tp,riskPct,costR,rr);
   return true;
}
bool Place(string sym,ENUM_TIMEFRAMES tf,bool bull,double entry,double sl,double tp,datetime bt,string key,bool preserveRequestedTarget=false,double requestedVolume=0.0){if(g_scanOnly){g_lastError="SCAN_ONLY: zero-balance LIVE mode; no order submitted";g_lastReason=g_lastError;return false;}if(PhoneTradeOutcomeUnresolved()){g_state="STOPPED";g_lastError="Previous order outcome is unresolved; reconcile broker history before any new entry";g_lastReason=g_lastError;return false;}if(!AccountIdentityMatches()){g_state="STOPPED";g_lastError="Actual broker identity or account mode no longer matches the provisioned profile";g_lastReason=g_lastError;return false;}if(g_expectedAccountMode=="LIVE"&&!MainExecutionLeaseReady()){g_lastError="Main Bridge OFFLINE — LIVE entries blocked; existing positions remain under broker-side protection";g_lastReason=g_lastError;return false;}if(g_state!="RUNNING"||g_lastAuthenticatedBridgeUtc==0||TimeGMT()-g_lastAuthenticatedBridgeUtc>=HEARTBEAT_STALE_SECONDS){g_state="STOPPED";g_lastError="No authenticated bridge response within HEARTBEAT_STALE_SECONDS=15; stopped without liquidation";g_lastReason=g_lastError;return false;}if(g_expectedAccountMode=="LIVE"&&(g_liveAuthorizedUntil<=0||TimeGMT()>=g_liveAuthorizedUntil)){g_state="STOPPED";g_lastError="LIVE authorization is absent or expired at the order boundary";g_lastReason=g_lastError;return false;}if(!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){g_lastReason="Terminal/broker trade permission unavailable";return false;}if(Seen(key)){g_lastReason="Duplicate signal/order key already submitted; resubmission blocked";return false;}
if(!RiskDayOK()||CountOurPositions()>=g_maxConcurrent){g_lastReason="Daily loss or concurrent position limit";return false;}
{string specWhy;if(!SymbolSpecsValid(sym,specWhy)){g_lastReason="Symbol specs fail closed: "+specWhy;return false;}}
if(!SessionAllowed()){g_lastReason="Outside the configured trading session (server time)";return false;}
if(AplusSpreadRatio(sym)>APLUS_SPREAD_MAX_RATIO){g_lastReason="Spread above 1.5x same-session baseline or baseline unavailable; entry blocked";return false;}
if(InpMaxSpreadPoints>0){MqlTick qs;if(SymbolInfoTick(sym,qs)){double sp=SymbolInfoDouble(sym,SYMBOL_POINT);if(sp>0&&(qs.ask-qs.bid)/sp>InpMaxSpreadPoints){g_lastReason="Spread too wide for a new entry";return false;}}}if(!SymbolSelect(sym,true)){g_lastReason="Symbol unavailable";return false;}MqlTick q;if(!SymbolInfoTick(sym,q)||q.bid<=0||q.ask<=q.bid||!QuoteFresh(sym,q)){g_lastReason="Quote stale before order";return false;}double point=SymbolInfoDouble(sym,SYMBOL_POINT),tick=SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_SIZE),stopLevel=SymbolInfoInteger(sym,SYMBOL_TRADE_STOPS_LEVEL)*point;if(point<=0||tick<=0){g_lastReason="Invalid symbol tick size";return false;}entry=bull?q.ask:q.bid;if(!Finite(sl)||!Finite(tp)||sl<=0||tp<=0){g_lastReason="Broker submission requires finite positive stop-loss and take-profit";return false;} sl=bull?MathFloor(sl/tick)*tick:MathCeil(sl/tick)*tick; tp=bull?MathCeil(tp/tick)*tick:MathFloor(tp/tick)*tick;sl=NormalizeDouble(sl,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));tp=NormalizeDouble(tp,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));if(sl<=0||tp<=0||(bull&&(sl>=entry||tp<=entry))||(!bull&&(sl<=entry||tp>=entry))||MathAbs(entry-sl)<MathMax(tick,stopLevel)){g_lastReason="Fresh quote violates stop/target side, minimum stop, or 2R";return false;}{string gateWhy;if(!ForexGateMirror(sym,bull,entry,sl,tp,g_riskPercent,0.0,gateWhy)){g_lastReason=gateWhy;Print(gateWhy);return false;}}double base=MathMin(AccountInfoDouble(ACCOUNT_BALANCE),AccountInfoDouble(ACCOUNT_EQUITY));if(!Finite(base)||base<=0||g_riskPercent<=0||g_riskPercent>0.5){g_lastReason="Invalid account/risk configuration";return false;}double loss=0;if(!OrderCalcProfit(bull?ORDER_TYPE_BUY:ORDER_TYPE_SELL,sym,1.0,entry,sl,loss)||!Finite(loss)||loss>=0){g_lastReason="Risk calculation failed";return false;}double commissionLot=VerifiedCommissionPerLot(sym);bool zeroCommissionModel=(InpCostModel=="ZERO_COMMISSION_SPREAD_ONLY");if(!Finite(commissionLot)||commissionLot<0||(!zeroCommissionModel&&commissionLot<=0)){g_lastReason="No verified broker commission cost for this symbol/account; trade blocked rather than assuming zero";return false;}ENUM_ORDER_TYPE orderType=bull?ORDER_TYPE_BUY:ORDER_TYPE_SELL;double spreadValue=0;if(!OrderCalcProfit(orderType,sym,1.0,bull?q.bid:q.ask,bull?q.ask:q.bid,spreadValue)||!Finite(spreadValue)||spreadValue<=0){g_lastReason="Unable to calculate live spread cost in account currency; trade blocked";return false;}double spreadCostPerLot=MathAbs(spreadValue);double conversionDistance=MathMin(1.0,entry*0.1);if(conversionDistance<tick)conversionDistance=tick;if(conversionDistance>=entry)conversionDistance=entry*0.5;double unitProfit=0;if(!Finite(conversionDistance)||conversionDistance<=0||!OrderCalcProfit(orderType,sym,1.0,entry,bull?entry+conversionDistance:entry-conversionDistance,unitProfit)||!Finite(unitProfit)||unitProfit<=0){g_lastReason="Unable to convert verified cost into target price";return false;}double adversePrice=entry+(bull?1.0:-1.0)*InpSlippageAllowancePoints*point,slippageOneLeg=0;if(!OrderCalcProfit(orderType,sym,1.0,entry,adversePrice,slippageOneLeg)||!Finite(slippageOneLeg)||slippageOneLeg<=0){g_lastReason="Unable to calculate conservative slippage allowance";return false;}double slippageAllowancePerLot=2.0*MathAbs(slippageOneLeg);double swapLot=SwapCostPerLot(sym,bull);if(!Finite(swapLot)||swapLot<0){g_lastReason="No verified swap cost for this symbol/account; trade blocked rather than assuming zero";return false;}double costPerLot=commissionLot+spreadCostPerLot+slippageAllowancePerLot+swapLot;double requiredGrossReward=2.0*MathAbs(loss)+3.0*costPerLot,requiredTargetDistance=requiredGrossReward*conversionDistance/MathAbs(unitProfit);if(preserveRequestedTarget){double suppliedDistance=MathAbs(tp-entry);if((bull&&tp<=entry)||(!bull&&tp>=entry)||suppliedDistance+tick*0.5<requiredTargetDistance){g_lastReason="Requested take-profit does not meet the cost-adjusted net 1:2 risk/reward requirement";return false;}}else{tp=bull?entry+requiredTargetDistance:entry-requiredTargetDistance;}tp=bull?MathCeil(tp/tick)*tick:MathFloor(tp/tick)*tick;tp=NormalizeDouble(tp,(int)SymbolInfoInteger(sym,SYMBOL_DIGITS));if((bull&&tp<=entry)||(!bull&&tp>=entry)||MathAbs(tp-entry)<MathMax(tick,stopLevel)){g_lastReason="Cost-adjusted target is not broker-valid";return false;}double budget=base*g_riskPercent/100.0,step=SymbolInfoDouble(sym,SYMBOL_VOLUME_STEP),vmin=SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN),vmax=SymbolInfoDouble(sym,SYMBOL_VOLUME_MAX),raw=budget/(MathAbs(loss)+costPerLot);double volumeCap=ScalingEligible()?g_maxVolume:g_initialVolume;/* legacy safety invariant: g_scalingEnabled?g_maxVolume:g_initialVolume; actual scaling is additionally gated by ScalingEligible(). */raw=MathMin(raw,volumeCap);if(step<=0||vmin<=0||raw<vmin){g_lastReason="Risk size below broker minimum";return false;}double maxRiskSafeVolume=NormalizeDouble(MathMin(vmax,MathFloor(raw/step+1e-10)*step),VolDigits(step));double vol=maxRiskSafeVolume;if(requestedVolume>0){double normalizedRequested=NormalizeDouble(MathFloor(requestedVolume/step+1e-10)*step,VolDigits(step));if(!Finite(requestedVolume)||requestedVolume<0.01||MathAbs(normalizedRequested-requestedVolume)>step*0.001||normalizedRequested>maxRiskSafeVolume+step*0.001){g_lastReason="Requested phone volume exceeds the live EA risk-, cost- and broker-volume-safe maximum";return false;}vol=normalizedRequested;}double checked=0,reward=0;if(vol<vmin||!OrderCalcProfit(orderType,sym,vol,entry,sl,checked)||!OrderCalcProfit(orderType,sym,vol,entry,tp,reward)){g_lastReason="Fresh-price broker risk/reward calculation failed";return false;}double netRisk=MathAbs(checked)+costPerLot*vol,netReward=reward-costPerLot*vol;if(netRisk>budget+0.01||netReward<=0||netReward+0.01<2.0*netRisk){g_lastReason="Fresh-price risk, verified round-turn costs, slippage allowance, or net 2R validation failed";return false;}long leverage=AccountInfoInteger(ACCOUNT_LEVERAGE);double freeMargin=AccountInfoDouble(ACCOUNT_MARGIN_FREE),usedMargin=AccountInfoDouble(ACCOUNT_MARGIN),equityNow=AccountInfoDouble(ACCOUNT_EQUITY);if(leverage<=0||!Finite(freeMargin)||freeMargin<=0||!Finite(equityNow)||equityNow<=0){g_lastReason="Insufficient free margin or leverage unavailable; no trade";g_sizeSymbol=sym;g_sizeLot=0;g_sizeRiskBudget=budget;g_sizeMarginOk=false;g_sizeReason=g_lastReason;return false;}double margin=0;bool marginOk=false;while(vol>=vmin-1e-12){if(!OrderCalcMargin(orderType,sym,vol,entry,margin)||!Finite(margin)||margin<0){g_lastReason="Margin calculation failed; no trade";return false;}double projectedLevel=(usedMargin+margin)>0?equityNow/(usedMargin+margin)*100.0:0;if(freeMargin>=margin*1.25&&projectedLevel>=150.0){marginOk=true;break;}vol=NormalizeDouble(vol-step,VolDigits(step));}g_sizeSymbol=sym;g_sizeRiskBudget=budget;g_sizeSlDistance=MathAbs(entry-sl);g_sizeMargin=margin;g_sizeMarginOk=marginOk;if(!marginOk||vol<vmin){g_sizeLot=0;g_lastReason="Insufficient free margin for minimum lot at 1:"+IntegerToString((int)leverage)+" leverage; no trade";g_sizeReason=g_lastReason;return false;}g_sizeLot=vol;g_sizeReason="Lot sized by risk, stop distance, contract/tick value and free margin";if(!RiskDayOK()){g_lastReason="Daily loss cap changed before order";return false;}if(!NewsClear(sym)){g_lastReason=g_newsDetail;g_sigState="REJECTED";g_sigExecutionState="NEWS_BLOCKED";g_sigRationale=g_newsDetail;return false;}if(!Remember(key)){g_lastReason="Signal deduplication state could not be persisted; order blocked";return false;}g_lastSignal=key;g_sigRequestedVolume=vol;g_sigExecutedVolume=0;g_sigOrder="";g_sigCommandId="";g_sigPosition="";g_sigEntry=entry;g_sigSL=sl;g_sigTP=tp;g_sigSubmittedAt=TimeGMT();g_sigExecutionState="SUBMISSION_INTENT";g_sigRationale="Durable order intent recorded; awaiting broker submission result";if(!PersistOrderState()){g_state="STOPPED";g_lastError="Order intent journal could not be verified; broker submission withheld";g_lastReason=g_lastError;g_sigExecutionState="JOURNAL_FAILURE";return false;}trade.SetExpertMagicNumber(InpMagic);trade.SetDeviationInPoints(InpDeviationPoints);trade.SetTypeFillingBySymbol(sym);bool ok=bull?trade.Buy(vol,sym,0,sl,tp,"DFX A+ "+g_strategy):trade.Sell(vol,sym,0,sl,tp,"DFX A+ "+g_strategy);uint rc=trade.ResultRetcode();if(!ok&&(rc==TRADE_RETCODE_REQUOTE||rc==TRADE_RETCODE_PRICE_CHANGED)){Sleep(300);MqlTick rq;if(SymbolInfoTick(sym,rq)&&QuoteFresh(sym,rq)){ok=bull?trade.Buy(vol,sym,0,sl,tp,"DFX A+ "+g_strategy):trade.Sell(vol,sym,0,sl,tp,"DFX A+ "+g_strategy);rc=trade.ResultRetcode();}}ulong deal=trade.ResultDeal();ulong order=trade.ResultOrder();if(!ok||(rc!=TRADE_RETCODE_DONE&&rc!=TRADE_RETCODE_PLACED&&rc!=TRADE_RETCODE_DONE_PARTIAL)||((rc==TRADE_RETCODE_DONE||rc==TRADE_RETCODE_DONE_PARTIAL)&&deal==0)){g_lastError=StringFormat("Order not verified retcode %u deal %I64u: %s",rc,deal,trade.ResultRetcodeDescription());g_lastReason=g_lastError;return false;}g_lastSignal=key;g_sigState="ORDER_ACCEPTED";g_sigExecutionState=rc==TRADE_RETCODE_PLACED?"ORDER_SUBMITTED":(rc==TRADE_RETCODE_DONE_PARTIAL?"PARTIALLY_FILLED":"FILLED");g_sigRetcode=IntegerToString((int)rc);g_sigDeal=(string)deal;g_sigOrder=(string)order;g_sigRequestedVolume=vol;g_sigExecutedVolume=deal>0?HistoryDealGetDouble(deal,DEAL_VOLUME):0;g_lastReason="Order accepted for processing, retcode="+IntegerToString((int)rc);g_sigRationale=(rc==TRADE_RETCODE_PLACED?"Order submitted; broker fill not confirmed":(rc==TRADE_RETCODE_DONE_PARTIAL?"Partial broker fill confirmed":"Broker fill confirmed"));if(!PersistOrderState()){g_sigExecutionState="SUBMISSION_UNKNOWN";g_sigRationale="Broker accepted request but result journal failed; outcome UNKNOWN and new entries stopped pending broker reconciliation";g_state="STOPPED";g_lastError=g_sigRationale;g_lastReason=g_lastError;return true;}return true;}

bool ExecutePhoneMarketOrder(string cfg,string requestId,string &outcome,string &message){
   outcome="REJECTED";
   message="Phone market order rejected before broker submission";
   if(g_scanOnly){message="SCAN_ONLY: zero-balance LIVE mode; no order submitted";return false;}
   string symbol=Trim(JStr(cfg,"symbol","")),side=Trim(JStr(cfg,"side",""));
   string login=JStr(cfg,"account_login",""),server=JStr(cfg,"account_server","");
   string mode=JStr(cfg,"account_mode","");
   double risk=JNum(cfg,"risk_percent",0),sl=JNum(cfg,"stop_loss",0),tp=JNum(cfg,"take_profit",0);
   double requestedVolume=JNum(cfg,"requested_volume",0);
   double expectedBid=JNum(cfg,"expected_bid",0),expectedAsk=JNum(cfg,"expected_ask",0);
   long quoteStamp=(long)JNum(cfg,"quote_timestamp_ms",0),expires=(long)JNum(cfg,"expires_at_epoch",0);
   if(!g_startupRecoveryReady){message="Startup broker snapshot and persisted journals are not reconciled; phone order withheld";return false;}
   if(StringLen(requestId)!=36||StringLen(symbol)<1||StringLen(symbol)>32||
      (side!="BUY"&&side!="SELL")){message="Invalid phone order request ID, symbol or side";return false;}
   if(login!=g_expectedLogin||server!=g_expectedServer||mode!=g_expectedAccountMode||
      !AccountIdentityMatches()){message="Phone order account/server/mode does not match the provisioned MT5 identity";return false;}
   if(!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||
      !AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){message="MT5 terminal or broker trade permission is unavailable";return false;}
   if(g_state!="READY"&&g_state!="RUNNING"){message="Phone market orders are blocked while the EA is "+g_state;return false;}
   if(g_lastAuthenticatedBridgeUtc==0||
      TimeGMT()-g_lastAuthenticatedBridgeUtc>=HEARTBEAT_STALE_SECONDS){message="Authenticated Bridge heartbeat is missing or stale";return false;}
   if(mode=="LIVE"&&!MainExecutionLeaseReady()){message="Codespaces Main Bridge is offline or its exclusive LIVE lease has expired; phone order blocked";return false;}
   if(risk<=0||risk>1.0||risk>g_riskPercent+0.0000001||!Finite(risk)||
      !Finite(requestedVolume)||requestedVolume<0.01||
      !Finite(sl)||!Finite(tp)||sl<=0||tp<=0){message="Phone order risk, requested volume or protective prices exceed the configured EA limits";return false;}
   if(expires<=0||(long)TimeGMT()>expires||quoteStamp<=0){message="Phone order request or broker quote has expired";return false;}
   long nowMs=(long)TimeGMT()*1000;
   if(quoteStamp>nowMs+3000||nowMs-quoteStamp>15000){message="Phone order quote is stale; refresh the MT5 quote before submitting";return false;}
   bool configured=false;
   for(int i=0;i<ArraySize(g_symbols);i++)if(symbol==Trim(g_symbols[i]))configured=true;
   if(!configured){
      message="Phone market order symbol is not a terminal-resolved locked-universe symbol in this EA configuration";
      return false;
   }
   if(!SymbolSelect(symbol,true)){message="Broker symbol is not available in this MT5 terminal";return false;}
   MqlTick q;
   if(!SymbolInfoTick(symbol,q)||q.bid<=0||q.ask<=q.bid||!QuoteFresh(symbol,q)){
      message="A fresh two-sided broker quote is unavailable";return false;
   }
   double point=SymbolInfoDouble(symbol,SYMBOL_POINT);
   if(point<=0||!Finite(expectedBid)||!Finite(expectedAsk)||expectedBid<=0||expectedAsk<expectedBid||
      MathAbs(q.bid-expectedBid)>MathMax(InpDeviationPoints,InpSlippageAllowancePoints)*point||
      MathAbs(q.ask-expectedAsk)>MathMax(InpDeviationPoints,InpSlippageAllowancePoints)*point){
      message="Broker quote moved outside the permitted deviation; refresh and confirm again";return false;
   }
   if((side=="BUY"&&(sl>=q.ask||tp<=q.ask))||
      (side=="SELL"&&(sl<=q.bid||tp>=q.bid))){
      message=side=="BUY"?"BUY protection must satisfy SL < current ask < TP":"SELL protection must satisfy TP < current bid < SL";
      return false;
   }
   if(g_expectedAccountMode=="LIVE"&&
      (g_liveAuthorizedUntil<=0||TimeGMT()>=g_liveAuthorizedUntil)){
      message="Current account-bound LIVE authorization is missing or expired";return false;
   }
   if(!RiskDayOK()||CountOurPositions()>=g_maxConcurrent){
      message="Daily risk guard or EA concurrent-position limit blocks this order";return false;
   }
   if(!NewsClear(symbol)){message=g_newsDetail;return false;}
   if(PhoneTradeOutcomeUnresolved()){
      g_state="STOPPED";
      outcome="REJECTED";
      message="A previous MT5 trade result is unresolved; this new phone order was not sent";
      return false;
   }

   string previousState=g_state;
   double previousRisk=g_riskPercent;
   g_riskPercent=risk;
   g_sigSymbol=symbol;
   g_sigTf="M5";
   g_sigDirection=side;
   g_sigEntry=side=="BUY"?q.ask:q.bid;
   g_sigSL=sl;
   g_sigTP=tp;
   g_sigRisk=risk;
   g_sigState="MANUAL_REQUEST";
   g_sigExecutionState="NONE";
   g_sigRationale="Phone request validated; broker submission not yet confirmed";
   g_sigRetcode="";
   g_sigDeal="";
   g_sigOrder="";
   g_sigCommandId="";
   g_sigPosition="";
   g_sigRequestedVolume=0;
   g_sigExecutedVolume=0;
   g_sigActualEntry=0;
   g_sigSubmittedAt=0;
   g_sigOpenedAt=0;
   g_state="RUNNING";
   bool placed=Place(symbol,PERIOD_M5,side=="BUY",side=="BUY"?q.ask:q.bid,
                     sl,tp,TimeCurrent(),"MANUAL-"+requestId,true,requestedVolume);
   g_riskPercent=previousRisk;
   if(g_state=="RUNNING")g_state=previousState;
   if(g_sigExecutionState=="SUBMISSION_INTENT"||g_sigExecutionState=="SUBMISSION_UNKNOWN"||
      g_sigExecutionState=="UNKNOWN_REQUIRES_RECONCILIATION"){
      g_state="STOPPED";
      outcome="UNKNOWN";
      message="Broker submission outcome is UNKNOWN; never resend this request. Reconcile the same request against MT5 history.";
      return false;
   }
   if(g_sigExecutionState=="JOURNAL_FAILURE"){
      outcome="REJECTED";
      message="Durable order journal could not be verified; broker submission was withheld";
      return false;
   }
   if(!placed){
      outcome="REJECTED";
      g_sigState="REJECTED";
      g_sigExecutionState="REJECTED";
      g_sigRationale=g_lastReason;
      message=StringLen(g_lastReason)>0?g_lastReason:"EA risk, cost, margin or broker validation rejected this order";
      return false;
   }
   if(g_sigExecutionState=="SUBMISSION_UNKNOWN"){
      outcome="UNKNOWN";
      message="Broker accepted the request but durable outcome reconciliation failed; do not resend";
      return false;
   }
   outcome="APPLIED";
   message="Broker accepted phone market order; execution state="+g_sigExecutionState+
           ". An accepted request is not necessarily a confirmed fill.";
   return true;
}


bool ExecutePhonePositionStopTighten(string cfg,string requestId,string commandId,string &outcome,string &message){
   outcome="REJECTED";
   message="Protective stop edit rejected before broker modification";
   string login=JStr(cfg,"account_login",""),server=JStr(cfg,"account_server","");
   string mode=JStr(cfg,"account_mode",""),symbol=JStr(cfg,"symbol","");
   string ticketText=JStr(cfg,"ticket","");
   string positionIdText=JStr(cfg,"position_id","");
   ulong ticket=(ulong)StringToInteger(ticketText);
   ulong expectedPositionId=(ulong)StringToInteger(positionIdText);
   double expectedStop=JNum(cfg,"expected_stop_loss",-1),newStop=JNum(cfg,"new_stop_loss",0);
   double expectedBid=JNum(cfg,"expected_bid",0),expectedAsk=JNum(cfg,"expected_ask",0);
   long quoteStamp=(long)JNum(cfg,"quote_timestamp_ms",0);
   long expires=(long)JNum(cfg,"expires_at_epoch",0);
   if(!g_startupRecoveryReady){message="Startup broker snapshot and persisted journals are not reconciled";return false;}
   if(PhoneTradeOutcomeUnresolved()){
      message="A previous MT5 trade result is unresolved; no new position edit was sent";
      return false;
   }
   if(StringLen(requestId)!=36||ticket==0||expectedPositionId==0||
      StringFormat("%I64u",ticket)!=ticketText||
      StringFormat("%I64u",expectedPositionId)!=positionIdText||symbol==""){
      message="Invalid canonical MT5 position ticket/identifier, symbol or request ID";return false;
   }
   if(login!=g_expectedLogin||server!=g_expectedServer||mode!=g_expectedAccountMode||
      !AccountIdentityMatches()){message="Position stop request does not match the provisioned MT5 account";return false;}
   if(!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||
      !AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){message="MT5 terminal or broker trade permission is unavailable";return false;}
   if(g_terminalToken==""||g_lastAuthenticatedBridgeUtc==0||
      TimeGMT()-g_lastAuthenticatedBridgeUtc>=HEARTBEAT_STALE_SECONDS){
      message="Authenticated Bridge heartbeat is missing or stale";return false;
   }
   // Tightening protection is risk-reducing: no LIVE lease required
   // (close/tighten stay unblocked); magic scope below is the gate.
   long nowMs=(long)TimeGMT()*1000;
   if(expires<=0||(long)TimeGMT()>expires||quoteStamp<=0||
      quoteStamp>nowMs+3000||nowMs-quoteStamp>15000){
      message="Position protection request or quote has expired";return false;
   }
   if(!PositionSelectByTicket(ticket)){message="The exact MT5 position ticket is no longer open";return false;}
   string actualSymbol=PositionGetString(POSITION_SYMBOL);
   ulong actualPositionId=(ulong)PositionGetInteger(POSITION_IDENTIFIER);
   long positionType=PositionGetInteger(POSITION_TYPE);
   double currentStop=PositionGetDouble(POSITION_SL);
   double currentTake=PositionGetDouble(POSITION_TP);
   double volume=PositionGetDouble(POSITION_VOLUME);
   double openPrice=PositionGetDouble(POSITION_PRICE_OPEN);
   if((ulong)PositionGetInteger(POSITION_MAGIC)!=(ulong)InpMagic){
      message="Position is not Bot-owned (magic scope); stop edit refused";return false;}
   if(actualSymbol!=symbol||actualPositionId!=expectedPositionId||
      (positionType!=POSITION_TYPE_BUY&&positionType!=POSITION_TYPE_SELL)||
      !Finite(currentStop)||!Finite(currentTake)||!Finite(expectedStop)||!Finite(newStop)||
      !Finite(expectedBid)||!Finite(expectedAsk)||expectedStop<0||newStop<=0||
      volume<=0||openPrice<=0){
      message="The selected broker position snapshot or stop prices are invalid";return false;
   }
   double point=SymbolInfoDouble(symbol,SYMBOL_POINT);
   double tick=SymbolInfoDouble(symbol,SYMBOL_TRADE_TICK_SIZE);
   int digits=(int)SymbolInfoInteger(symbol,SYMBOL_DIGITS);
   if(point<=0||tick<=0){message="Broker point/tick metadata is unavailable";return false;}
   MqlTick q;
   if(!SymbolInfoTick(symbol,q)||!QuoteFresh(symbol,q)||q.bid<=0||q.ask<=q.bid){
      message="A fresh two-sided broker quote is unavailable";return false;
   }
   double tolerance=MathMax(tick*0.5,point*0.5);
   double quoteDeviation=MathMax(InpDeviationPoints,InpSlippageAllowancePoints)*point;
   if(MathAbs(currentStop-expectedStop)>tolerance||
      MathAbs(q.bid-expectedBid)>quoteDeviation||MathAbs(q.ask-expectedAsk)>quoteDeviation){
      message="Position SL or broker quote changed since the phone review; refresh and review again";return false;
   }
   long stopPoints=SymbolInfoInteger(symbol,SYMBOL_TRADE_STOPS_LEVEL);
   long freezePoints=SymbolInfoInteger(symbol,SYMBOL_TRADE_FREEZE_LEVEL);
   double minimumGap=MathMax((double)stopPoints,(double)freezePoints)*point;
   bool buy=(positionType==POSITION_TYPE_BUY);
   newStop=NormalizeDouble(buy?MathCeil(newStop/tick)*tick:MathFloor(newStop/tick)*tick,digits);
   bool tighter=buy?(expectedStop<=0||newStop>expectedStop+tolerance)
                    :(expectedStop<=0||newStop<expectedStop-tolerance);
   bool validSide=buy?(newStop<q.bid-minimumGap):(newStop>q.ask+minimumGap);
   if(!tighter||!validSide){
      message="Broker stop/freeze distance or monotonic-tightening rule rejected this change; stops cannot be widened or removed";
      return false;
   }

   // Persist the exact request and intended protection before asking the broker.
   g_lastSignal="TIGHTEN-"+requestId;
   g_sigSymbol=symbol;
   g_sigTf="M5";
   g_sigDirection=buy?"BUY":"SELL";
   g_sigEntry=openPrice;
   g_sigActualEntry=currentStop;
   g_sigSL=newStop;
   g_sigTP=currentTake;
   g_sigRisk=g_riskPercent;
   g_sigState="MANUAL_MANAGEMENT";
   g_sigExecutionState="POSITION_SL_MODIFY_INTENT";
   g_sigRationale="Phone requested a strictly tighter SL; TP is to remain unchanged";
   g_sigRetcode="";
   g_sigDeal="";
   g_sigOrder="";
   g_sigCommandId=commandId;
   g_sigPosition=(string)ticket;
   g_sigRequestedVolume=0;
   g_sigExecutedVolume=0;
   g_sigSubmittedAt=TimeGMT();
   g_sigOpenedAt=0;
   if(!PersistOrderState()){
      g_sigExecutionState="JOURNAL_FAILURE";
      g_sigRationale="Protective stop intent could not be durably recorded; broker modification withheld";
      g_state="STOPPED";
      message=g_sigRationale;
      return false;
   }

   bool requested=trade.PositionModify(ticket,newStop,currentTake);
   uint retcode=trade.ResultRetcode();
   g_sigRetcode=IntegerToString((int)retcode);
   if(!requested||retcode!=TRADE_RETCODE_DONE){
      if(retcode==0||retcode==TRADE_RETCODE_TIMEOUT){
         outcome="UNKNOWN";
         g_sigExecutionState="SUBMISSION_UNKNOWN";
         g_sigRationale="Broker response to stop modification is unknown; reconcile the same position and do not resend";
         message=g_sigRationale;
      }else{
         outcome="REJECTED";
         g_sigExecutionState="POSITION_SL_NOT_APPLIED";
         g_sigRationale="Broker rejected stop modification: "+trade.ResultRetcodeDescription();
         message=g_sigRationale;
      }
      if(!PersistOrderState()){
         g_sigExecutionState="SUBMISSION_UNKNOWN";
         g_state="STOPPED";
         message="Broker stop response received but outcome journal failed; reconciliation required and no retry is permitted";
         outcome="UNKNOWN";
      }
      return false;
   }

   if(PositionSelectByTicket(ticket)){
      double actualStop=PositionGetDouble(POSITION_SL);
      double actualTake=PositionGetDouble(POSITION_TP);
      if(MathAbs(actualStop-newStop)<=tolerance&&MathAbs(actualTake-currentTake)<=tolerance){
         g_sigExecutionState="POSITION_SL_TIGHTENED";
         g_sigState="MANUAL_MANAGEMENT";
         g_sigRationale="Broker-confirmed tighter stop-loss; the existing take-profit is unchanged";
         outcome="APPLIED";
         message="Broker confirmed tighter SL for position "+ticketText+"; existing TP was preserved";
      }else{
         g_sigExecutionState="SUBMISSION_UNKNOWN";
         g_sigRationale="Broker accepted the stop request but fresh position SL/TP did not yet reconcile";
         outcome="UNKNOWN";
         message=g_sigRationale+"; do not resend";
      }
   }else{
      g_sigExecutionState="SUBMISSION_UNKNOWN";
      g_sigRationale="Position disappeared while reconciling the stop change; broker outcome requires review";
      outcome="UNKNOWN";
      message=g_sigRationale+"; do not resend";
   }
   if(!PersistOrderState()){
      g_sigExecutionState="SUBMISSION_UNKNOWN";
      g_state="STOPPED";
      g_sigRationale="Broker response received but result journal failed; outcome UNKNOWN and no retry is permitted";
      outcome="UNKNOWN";
      message=g_sigRationale;
   }
   return outcome=="APPLIED";
}

void RetryPhonePositionStopAck(){
   if(g_sigCommandId==""||
      (g_sigExecutionState!="POSITION_SL_TIGHTENED"&&g_sigExecutionState!="POSITION_SL_NOT_APPLIED"))return;
   if(g_lastStopAckAttemptUtc>0&&TimeGMT()-g_lastStopAckAttemptUtc<5)return;
   g_lastStopAckAttemptUtc=TimeGMT();
   string finalOutcome=g_sigExecutionState=="POSITION_SL_TIGHTENED"?"APPLIED":"REJECTED";
   if(Ack(g_sigCommandId,finalOutcome,g_sigRationale,"")){
      g_sigCommandId="";
      if(!PersistOrderState()){
         g_state="STOPPED";
         g_lastError="Final protective-stop acknowledgement was accepted but clearing its journal could not be persisted; restart reconciliation is required";
      }
   }
}
void ReconcilePhonePositionStopState(){
   if(g_sigExecutionState=="POSITION_SL_TIGHTENED"||g_sigExecutionState=="POSITION_SL_NOT_APPLIED"){
      RetryPhonePositionStopAck();
      return;
   }
   if(StringFind(g_lastSignal,"TIGHTEN-")!=0||
      (g_sigExecutionState!="POSITION_SL_MODIFY_INTENT"&&g_sigExecutionState!="SUBMISSION_UNKNOWN"))return;
   ulong ticket=(ulong)StringToInteger(g_sigPosition);
   if(ticket==0||!PositionSelectByTicket(ticket))return;
   double actualStop=PositionGetDouble(POSITION_SL);
   double actualTake=PositionGetDouble(POSITION_TP);
   string symbol=PositionGetString(POSITION_SYMBOL);
   double tick=SymbolInfoDouble(symbol,SYMBOL_TRADE_TICK_SIZE);
   if(tick<=0)return;
   double tolerance=tick*0.5;
   if(MathAbs(actualTake-g_sigTP)>tolerance)return;
   if(MathAbs(actualStop-g_sigSL)<=tolerance){
      g_sigExecutionState="POSITION_SL_TIGHTENED";
      g_sigState="MANUAL_MANAGEMENT";
      g_sigRationale="Reconciled from the current broker position after an uncertain response; TP remained unchanged";
   }else if(MathAbs(actualStop-g_sigActualEntry)<=tolerance){
      // A timed-out server request can still be in flight. Do not call it
      // unapplied until the same broker position has remained unchanged for
      // a conservative reconciliation interval.
      if(g_sigSubmittedAt<=0||TimeGMT()-g_sigSubmittedAt<30)return;
      g_sigExecutionState="POSITION_SL_NOT_APPLIED";
      g_sigState="MANUAL_MANAGEMENT";
      g_sigRationale="After the reconciliation interval, the broker position still has its original SL and TP; no change was applied";
   }else return;
   if(!PersistOrderState()){
      g_sigExecutionState="SUBMISSION_UNKNOWN";
      g_state="STOPPED";
      g_lastError="Protective stop reconciliation could not be persisted; new trading actions are blocked";
      return;
   }
   RetryPhonePositionStopAck();
}


void SetWait(string sym,string tf,string why){g_sigState="WAIT";g_sigExecutionState="NONE";g_sigCommandId="";g_sigSymbol=sym;g_sigTf=tf;g_sigDirection="";g_sigEntry=0;g_sigSL=0;g_sigTP=0;g_sigRisk=g_riskPercent;g_sigRequestedVolume=0;g_sigExecutedVolume=0;g_sigRationale=why;g_sigRetcode="";g_sigDeal="";g_sigOrder="";g_sigPosition="";g_lastReason=why;}

// ===== A+ scanner: strength, HTF bias, ranking, guards, daily risk =====
double AplusEma50(string sym,ENUM_TIMEFRAMES tf,double &slope){
   slope=0;MqlRates r[];ArraySetAsSeries(r,true);
   if(CopyRates(sym,tf,1,80,r)<80)return 0;
   double k=2.0/51.0,ema=r[79].close,emaPrev=0;
   for(int i=78;i>=0;i--){emaPrev=ema;ema=r[i].close*k+ema*(1.0-k);}
   slope=ema-emaPrev;return ema;
}
int AplusStructure(string sym,ENUM_TIMEFRAMES tf){
   MqlRates r[];if(!ClosedRates(sym,tf,r,60))return 0;
   double lastSH=0,prevSH=0,lastSL=0,prevSL=0;
   for(int i=40;i>=3;i--){
      if(r[i].high>r[i-1].high&&r[i].high>r[i-2].high&&r[i].high>r[i+1].high&&r[i].high>r[i+2].high){prevSH=lastSH;lastSH=r[i].high;}
      if(r[i].low<r[i-1].low&&r[i].low<r[i-2].low&&r[i].low<r[i+1].low&&r[i].low<r[i+2].low){prevSL=lastSL;lastSL=r[i].low;}
   }
   if(lastSH<=0||lastSL<=0||prevSH<=0||prevSL<=0)return 0;
   if(lastSH>prevSH&&lastSL>prevSL)return 1;
   if(lastSH<prevSH&&lastSL<prevSL)return -1;
   return 0;
}
int AplusHtfBias(string sym,double &quality){
   quality=0;int dirs[2];ENUM_TIMEFRAMES tfs[2]={PERIOD_H4,PERIOD_H1};
   for(int i=0;i<2;i++){
      int st=AplusStructure(sym,tfs[i]);double slope=0;double ema=AplusEma50(sym,tfs[i],slope);
      MqlRates r[];if(ema<=0||!ClosedRates(sym,tfs[i],r,3))return 0;
      int emaDir=(r[0].close>ema&&slope>0)?1:((r[0].close<ema&&slope<0)?-1:0);
      if(st==0||emaDir==0||st!=emaDir)return 0;
      dirs[i]=st;
   }
   if(dirs[0]!=dirs[1])return 0;
   quality=1.0;return dirs[0];
}
// Graded HTF: H4/H1 structure + EMA each contribute; binary all-or-nothing
// froze scores at the 45 cap. Trade gate still requires quality>=0.75.
int AplusHtfBiasGraded(string sym,double &quality){
   quality=0;double vote=0;ENUM_TIMEFRAMES tfs[2]={PERIOD_H4,PERIOD_H1};double wts[2]={0.55,0.45};
   for(int i=0;i<2;i++){
      int st=AplusStructure(sym,tfs[i]);double slope=0;double ema=AplusEma50(sym,tfs[i],slope);
      MqlRates r[];if(ema<=0||!ClosedRates(sym,tfs[i],r,3))continue;
      int emaDir=(r[0].close>ema&&slope>0)?1:((r[0].close<ema&&slope<0)?-1:0);
      vote+=wts[i]*(0.6*st+0.4*emaDir);
   }
   quality=MathMin(1.0,MathAbs(vote));
   return vote>=0.25?1:(vote<=-0.25?-1:0);
}
double AplusMovePct(string sym,ENUM_TIMEFRAMES tf,int bars,bool forming){
   MqlRates r[];ArraySetAsSeries(r,true);
   int start=forming?0:1;
   if(CopyRates(sym,tf,start,bars+1,r)<bars+1||r[bars].close<=0)return EMPTY_VALUE;
   return (r[0].close-r[bars].close)/r[bars].close*100.0;
}
double AplusH1MovePct(string sym){
   MqlRates r[];ArraySetAsSeries(r,true);
   if(CopyRates(sym,PERIOD_H1,1,25,r)<25||r[24].close<=0)return EMPTY_VALUE;
   return (r[0].close-r[24].close)/r[24].close*100.0;
}
string AplusBase(string sym){string c=SymbolInfoString(sym,SYMBOL_CURRENCY_BASE);
   if(c!="")return c;string u=sym;StringToUpper(u);return StringSubstr(u,0,3);}
string AplusQuote(string sym){string c=SymbolInfoString(sym,SYMBOL_CURRENCY_PROFIT);
   if(c!="")return c;string u=sym;StringToUpper(u);return StringSubstr(u,3,3);}
bool AplusIsFx(string sym){
   string cur[8]={"USD","EUR","GBP","JPY","AUD","CAD","NZD","CHF"};
   bool b=false,q=false;
   for(int c=0;c<8;c++){if(cur[c]==AplusBase(sym))b=true;if(cur[c]==AplusQuote(sym))q=true;}
   return b&&q;
}
// Currency strength from H1 % moves across the 7 FX pairs in the universe:
// pair move = strength(base)-strength(quote); average each currency's
// signed contributions, normalized by mean absolute strength.
void AplusStrength(double &strength[]){
   string cur[8]={"USD","EUR","GBP","JPY","AUD","CAD","NZD","CHF"};
   ArrayResize(strength,8);ArrayInitialize(strength,0);
   double cnt[8];ArrayInitialize(cnt,0);
   for(int i=0;i<ArraySize(g_symbols);i++){
      string sym=g_symbols[i];if(!AplusIsFx(sym))continue; // metals/crypto/indices must not pollute FX strength
      double mvH=AplusH1MovePct(sym),mv15=AplusMovePct(sym,PERIOD_M15,16,true),mv5=AplusMovePct(sym,PERIOD_M5,12,true);
      if(mvH==EMPTY_VALUE&&mv15==EMPTY_VALUE&&mv5==EMPTY_VALUE)continue;
      double mv=0,wsum=0;
      if(mvH!=EMPTY_VALUE){mv+=0.5*mvH;wsum+=0.5;}
      if(mv15!=EMPTY_VALUE){mv+=0.3*mv15;wsum+=0.3;}
      if(mv5!=EMPTY_VALUE){mv+=0.2*mv5;wsum+=0.2;}
      mv/=wsum; // H1 anchor + live M15/M5 so strength moves intra-hour
      for(int c=0;c<8;c++){
         if(cur[c]==AplusBase(sym)){strength[c]+=mv;cnt[c]++;}
         if(cur[c]==AplusQuote(sym)){strength[c]-=mv;cnt[c]++;}
      }
   }
   double meanAbs=0;int n=0;
   for(int c=0;c<8;c++){if(cnt[c]>0){strength[c]/=cnt[c];meanAbs+=MathAbs(strength[c]);n++;}}
   if(n>0&&meanAbs>0){meanAbs/=n;for(int c=0;c<8;c++)strength[c]/=meanAbs;}
}
double AplusStrengthOf(string ccy,double &strength[]){
   string cur[8]={"USD","EUR","GBP","JPY","AUD","CAD","NZD","CHF"};
   for(int c=0;c<8;c++)if(cur[c]==ccy)return strength[c];
   return 0;
}
bool AplusSessionOk(){
   MqlDateTime x;TimeToStruct(TimeGMT(),x);int m=x.hour*60+x.min;
   return (m>=480&&m<720)||(m>=780&&m<1020); // London 08-12, NY 13-17 GMT
}
// Spread guard units: current (ask-bid)/SYMBOL_POINT in POINTS vs median
// MqlRates.spread, also POINTS (MT5 bar spread field). Ratio dimensionless;
// point size cancels per symbol (XAU 0.01, JPY 0.001, FX 0.00001) — no
// points-vs-pips factor. Baseline = rolling median of same-session M5 bar
// spreads over ~5 days (London 08-12 / NY 13-17 / other GMT), true median.
// Typical live spread in PRICE units, measured on Deriv-Demo in active
// session (calibration audit 2026-12-29: EURUSD 11pts, GBPUSD 11, AUDUSD 7,
// USDCAD 10, EURJPY 12, USDJPY 9, USDCHF 6, NZDUSD 11, GBPJPY 13,
// XAUUSD 16 at Deriv point conventions; XAGUSD/EURGBP/indices/crypto from
// live tick sampling on destiny the same day). MT5 bar-spread medians
// understate live spread badly (EURUSD bar median 2pts vs live ~11pts, so
// a normal live spread read ratio 5.50 against the 1.5 gate and even a
// Tier A FX setup was spread-cancelled). The baseline is therefore floored
// at 0.8*typical live spread, mirroring bridge/calibration.py. Price units
// (not points) keep the floor correct across brokers with different point
// sizes. Symbols not listed keep the unfloored bar-median baseline.
// The 1.5 spread-ratio gate itself is unchanged.
double AplusTypicalLiveSpreadPrice(string sym){
   string s=sym;StringToUpper(s);
   if(StringFind(s,"EURUSD")==0)return 0.00011;
   if(StringFind(s,"GBPUSD")==0)return 0.00011;
   if(StringFind(s,"AUDUSD")==0)return 0.00007;
   if(StringFind(s,"NZDUSD")==0)return 0.00011;
   if(StringFind(s,"USDCAD")==0)return 0.00010;
   if(StringFind(s,"USDCHF")==0)return 0.00006;
   if(StringFind(s,"EURGBP")==0)return 0.00007;
   if(StringFind(s,"USDJPY")==0)return 0.009;
   if(StringFind(s,"EURJPY")==0)return 0.012;
   if(StringFind(s,"GBPJPY")==0)return 0.013;
   if(StringFind(s,"XAUUSD")==0||StringFind(s,"GOLD")==0)return 0.16;
   if(StringFind(s,"XAGUSD")==0||StringFind(s,"SILVER")==0)return 0.030;
   if(StringFind(s,"BTCUSD")==0)return 18.42;
   if(StringFind(s,"ETHUSD")==0)return 1.58;
   if(StringFind(s,"WALL STREET 30")==0||StringFind(s,"WS30")==0||StringFind(s,"US30")==0)return 1.80;
   if(StringFind(s,"US TECH 100")==0||StringFind(s,"USTEC")==0||StringFind(s,"NAS100")==0||StringFind(s,"US100")==0)return 0.90;
   if(StringFind(s,"US SP 500")==0||StringFind(s,"SPX500")==0||StringFind(s,"US500")==0)return 0.36;
   return 0.0;
}
double AplusSpreadBaseline(string sym,double &curOut){
   curOut=0;MqlTick q;if(!SymbolInfoTick(sym,q)||q.ask<=q.bid)return 0;
   double point=SymbolInfoDouble(sym,SYMBOL_POINT);if(point<=0)return 0;
   curOut=(q.ask-q.bid)/point;
   // Bar times are broker server time; bucket "now" in server time too.
   // Bucketing now in GMT while bars are server time shifted the session
   // by the broker offset (FBS GMT+2/+3) and compared unlike sessions.
   MqlDateTime now;TimeToStruct(TimeTradeServer(),now);
   int bucket=(now.hour>=8&&now.hour<12)?1:((now.hour>=13&&now.hour<17)?2:0);
   MqlRates r[];ArraySetAsSeries(r,true);
   int got=CopyRates(sym,PERIOD_M5,1,1500,r);
   if(got<50)return 0;
   double spreads[];int n=0;
   for(int i=0;i<got;i++){
      if(r[i].spread<=0)continue;
      MqlDateTime b;TimeToStruct(r[i].time,b); // bar time is broker time; bucket by hour-of-day consistency
      int bb=(b.hour>=8&&b.hour<12)?1:((b.hour>=13&&b.hour<17)?2:0);
      if(bucket!=0&&bb!=bucket)continue;
      ArrayResize(spreads,n+1);spreads[n++]=(double)r[i].spread;
   }
   // Sparse same-session sample: no baseline, fail closed. Mixing other
   // sessions understates the London/NY baseline and admits wide spreads.
   if(n<30)return 0;
   ArraySort(spreads);
   double median=(n%2==1)?spreads[n/2]:(spreads[n/2-1]+spreads[n/2])/2.0;
   double typical=AplusTypicalLiveSpreadPrice(sym);
   if(typical>0&&point>0)median=MathMax(median,0.8*typical/point);
   return median;
}
double AplusSpreadRatio(string sym){
   double cur=0;double median=AplusSpreadBaseline(sym,cur);
   if(median<=0||cur<=0)return 99; // fail closed: no baseline, no entry
   return cur/median;
}
void AplusDailyStats(int &trades,int &losses,double &pnl){
   trades=0;losses=0;pnl=0;
   MqlDateTime p;TimeToStruct(TimeCurrent(),p);p.hour=0;p.min=0;p.sec=0;
   datetime dayStart=StructToTime(p);
   if(HistorySelect(dayStart,TimeCurrent())){
      for(int i=HistoryDealsTotal()-1;i>=0;i--){
         ulong t=HistoryDealGetTicket(i);if(!t)continue;
         if((long)HistoryDealGetInteger(t,DEAL_MAGIC)!=(long)InpMagic)continue;
         long entry=HistoryDealGetInteger(t,DEAL_ENTRY);
         double profit=HistoryDealGetDouble(t,DEAL_PROFIT)+HistoryDealGetDouble(t,DEAL_SWAP)+HistoryDealGetDouble(t,DEAL_COMMISSION);
         if(entry==DEAL_ENTRY_IN)trades++;
         if(entry==DEAL_ENTRY_OUT||entry==DEAL_ENTRY_OUT_BY){pnl+=profit;if(profit<0)losses++;}
      }
   }
   // Floating P/L of Bot-owned (own magic) positions only. ACCOUNT_PROFIT
   // blends manual/other-EA exposure into the Bot daily stop.
   for(int i=PositionsTotal()-1;i>=0;i--){
      ulong t=PositionGetTicket(i);
      if(t>0&&(ulong)PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic)
         pnl+=PositionGetDouble(POSITION_PROFIT)+PositionGetDouble(POSITION_SWAP);
   }
}

// ===== Brain: regime, liquidity, AMD, patterns, macro, ensemble =====
string BrainRegime(string sym,int &biasOut,double &confOut){
   biasOut=0;confOut=0.5;
   MqlRates r[];if(!ClosedRates(sym,PERIOD_H1,r,80))return "RANGING";
   double atr=AtrClosed(sym,PERIOD_H1);if(!Finite(atr)||atr<=0)return "RANGING";
   double ranges[];ArrayResize(ranges,60);int below=0;
   for(int i=0;i<60;i++){ranges[i]=r[i].high-r[i].low;if(ranges[i]<atr)below++;}
   double atrPct=100.0*below/60.0;
   double net=MathAbs(r[0].close-r[19].close),path=0;
   for(int i=0;i<19;i++)path+=MathAbs(r[i].close-r[i+1].close);
   double eff=path>0?net/path:0;
   double slope=0;double ema=AplusEma50(sym,PERIOD_H1,slope);
   int st=AplusStructure(sym,PERIOD_H1);
   biasOut=st!=0?st:(slope>0.03*atr?1:(slope<-0.03*atr?-1:0));
   double disp=MathAbs(r[0].close-r[0].open)/atr;
   MqlRates m15[];bool choch=false;
   if(ClosedRates(sym,PERIOD_M15,m15,30)){
      double mAtr=AtrClosed(sym,PERIOD_M15);
      if(Finite(mAtr)&&mAtr>0)choch=MathAbs(m15[0].close-m15[0].open)>=0.8*mAtr&&
         ((biasOut>0&&m15[0].close<m15[0].open)||(biasOut<0&&m15[0].close>m15[0].open));}
   if(choch&&disp>=0.8){confOut=0.75;return "REVERSAL-RISK";}
   if(atrPct>=80&&disp>=1.0){confOut=0.8;return "EXPANSION";}
   if(atrPct<=25&&eff<0.35){confOut=0.75;return "COMPRESSION";}
   if(st!=0&&eff>=0.45&&MathAbs(slope)>=0.03*atr){confOut=MathMin(0.95,0.55+eff*0.4);return "TRENDING";}
   confOut=0.65;return "RANGING";
}
double BrainLiquidityDest(string sym,int bias,double price,double &above,double &below){
   above=0;below=0;double bestAbove=DBL_MAX,bestBelow=0;
   ENUM_TIMEFRAMES tfs[3]={PERIOD_H1,PERIOD_D1,PERIOD_W1};
   for(int t=0;t<3;t++){MqlRates r[];int need=t==0?60:10;
      if(!ClosedRates(sym,tfs[t],r,need))continue;
      for(int i=0;i<need;i++){
         if(r[i].high>price)bestAbove=MathMin(bestAbove,r[i].high);
         if(r[i].low<price)bestBelow=MathMax(bestBelow,r[i].low);}}
   int digits=(int)SymbolInfoInteger(sym,SYMBOL_DIGITS);
   double step=digits<=3?0.5:0.005; // round-number liquidity
   double up=MathCeil(price/step)*step,down=MathFloor(price/step)*step;
   if(up>price)bestAbove=MathMin(bestAbove,up);
   if(down<price)bestBelow=MathMax(bestBelow,down);
   above=bestAbove<DBL_MAX?bestAbove:0;below=bestBelow;
   // Destination must be a real draw, not a round number on top of price:
   // if nearest pool is <0.5 H1 ATR away, keep it as nearest but the
   // trigger RR gate will cancel with reason rather than chase.
   return bias>0?above:(bias<0?below:0);
}
string BrainAmd(string sym){
   MqlDateTime x;TimeToStruct(TimeGMT(),x);
   MqlRates r[];bool swept=false,disp=false;
   if(ClosedRates(sym,PERIOD_H1,r,30)){
      double asiaHi=-DBL_MAX,asiaLo=DBL_MAX;
      for(int i=0;i<24;i++){MqlDateTime b;TimeToStruct(r[i].time,b);
         if(b.hour<8){asiaHi=MathMax(asiaHi,r[i].high);asiaLo=MathMin(asiaLo,r[i].low);}}
      double atr=AtrClosed(sym,PERIOD_H1);
      if(asiaHi>asiaLo&&Finite(atr)&&atr>0){
         swept=(r[0].high>asiaHi&&r[0].close<asiaHi)||(r[0].low<asiaLo&&r[0].close>asiaLo);
         disp=MathAbs(r[0].close-r[0].open)>=0.8*atr;}}
   if(x.hour<8)return "ACCUMULATION (Asia range)";
   if(x.hour<12&&swept&&!disp)return "MANIPULATION (London sweep)";
   if(x.hour>=8&&x.hour<17&&disp)return "DISTRIBUTION (expansion to destination)";
   if(x.hour<12)return "MANIPULATION_WATCH";
   return x.hour<17?"DISTRIBUTION_WATCH":"OFF_SESSION";
}
string BrainPattern(string sym,int &dirOut,double &qualityOut,double &boundaryOut){
   dirOut=0;qualityOut=0;boundaryOut=0;
   MqlRates r[];if(!ClosedRates(sym,PERIOD_M15,r,80))return "NONE";
   double atr=AtrClosed(sym,PERIOD_M15);if(!Finite(atr)||atr<=0)return "NONE";
   double hs[],ls[];int hn=0,ln=0;
   for(int i=60;i>=3;i--){
      if(r[i].high>r[i-1].high&&r[i].high>r[i+1].high){ArrayResize(hs,hn+1);hs[hn++]=r[i].high;}
      if(r[i].low<r[i-1].low&&r[i].low<r[i+1].low){ArrayResize(ls,ln+1);ls[ln++]=r[i].low;}}
   if(hn<2||ln<2)return "NONE";
   double tol=0.25*atr,h1=hs[hn-1],h2=hs[hn-2],l1=ls[ln-1],l2=ls[ln-2];
   if(hn>=3&&hs[hn-2]>hs[hn-3]+tol&&hs[hn-2]>h1+tol){dirOut=-1;qualityOut=0.85;boundaryOut=MathMin(l1,l2);return "HEAD_AND_SHOULDERS";}
   if(ln>=3&&ls[ln-2]<ls[ln-3]-tol&&ls[ln-2]<l1-tol){dirOut=1;qualityOut=0.85;boundaryOut=MathMax(h1,h2);return "INVERSE_HEAD_AND_SHOULDERS";}
   bool flatH=MathAbs(h1-h2)<=tol,flatL=MathAbs(l1-l2)<=tol,riseL=l1>l2+tol,fallH=h1<h2-tol;
   if(flatH&&riseL){dirOut=1;qualityOut=0.8;boundaryOut=h1;return "ASCENDING_TRIANGLE";}
   if(flatL&&fallH){dirOut=-1;qualityOut=0.8;boundaryOut=l1;return "DESCENDING_TRIANGLE";}
   if(riseL&&fallH){qualityOut=0.7;boundaryOut=(h1+l1)/2;return "SYMMETRICAL_TRIANGLE";}
   if(flatH&&flatL){qualityOut=0.65;boundaryOut=h1;return "RECTANGLE";}
   if(h1>h2&&riseL&&(h1-l1)<(h2-l2)*0.7){dirOut=1;qualityOut=0.7;boundaryOut=h1;return "BULL_FLAG";}
   if(fallH&&l1<l2&&(h1-l1)<(h2-l2)*0.7){dirOut=-1;qualityOut=0.7;boundaryOut=l1;return "BEAR_FLAG";}
   if(riseL&&h1>h2){dirOut=-1;qualityOut=0.65;boundaryOut=l1;return "RISING_WEDGE";}
   if(fallH&&l1<l2){dirOut=1;qualityOut=0.65;boundaryOut=h1;return "FALLING_WEDGE";}
   return "NONE";
}
double BrainMacro(string sym,int bias,double diff,string &label,
                  double usdStrength,double &gold24hOut,bool &goldOkOut,
                  int &dxyBiasOut,bool &dxyOkOut){
   // Macro context (log + bounded brainAdj only; never a standalone gate).
   // Scored parts: DXY agreement (only if the broker actually provides a
   // DXY symbol AND the pair has a USD leg) + currency-strength diff.
   // Gold 24h move vs USD strength is LOG-ONLY context: the old label
   // claimed "gold/USD-inverse" while no gold value was ever read, and
   // the diff part double-counts the strength score by design (bounded
   // 3pts). Scoring gold needs a pre-registered test, not a silent add.
   // Rates/yields: no source on terminal -> absent, never fabricated.
   gold24hOut=0;goldOkOut=false;dxyBiasOut=0;dxyOkOut=false;
   string dxyNames[3]={"DXY","USDX","DX"};
   for(int i=0;i<3;i++){if(!SymbolSelect(dxyNames[i],true))continue;
      MqlTick q;if(!SymbolInfoTick(dxyNames[i],q)||q.bid<=0)continue;
      double mv=AplusH1MovePct(dxyNames[i]);if(mv==EMPTY_VALUE)continue;
      dxyBiasOut=mv>0?1:(mv<0?-1:0);dxyOkOut=true;break;}
   for(int i=0;i<ArraySize(g_symbols);i++){
      string u=g_symbols[i];StringToUpper(u);
      if(StringFind(u,"XAUUSD")==0||StringFind(u,"GOLD")==0){
         double mv=AplusH1MovePct(g_symbols[i]);
         if(mv!=EMPTY_VALUE){gold24hOut=mv;goldOkOut=true;}
         break;}}
   double parts=0;int n=0;label="";
   int usdSide=AplusQuote(sym)=="USD"?-1:(AplusBase(sym)=="USD"?1:0);
   if(dxyOkOut&&usdSide!=0){
      // Flat DXY (bias 0) is neutral 0.5, not bearish; a non-USD pair
      // (EURGBP) renormalizes instead of scoring a forced 0.
      parts+=(dxyBiasOut==0?0.5:((bias*usdSide*dxyBiasOut>0)?1:0));n++;
      label+="DXYbias="+IntegerToString(dxyBiasOut)+" ";}
   else label+=dxyOkOut?"DXY:n/a-nonUSD ":"DXY:UNAVAILABLE ";
   double diffPart=MathMax(0,MathMin(1,diff/2.0));
   parts+=diffPart;n++;
   double score=n>0?parts/n:0;
   label+=StringFormat("macro=%.2f diff=%.2f usdStr=%+.2f gold24h=%s",
      score,diff,usdStrength,
      goldOkOut?StringFormat("%+.2f%%",gold24hOut):"UNAVAILABLE");
   return score;
}
bool BrainEnsemble(string sym,int bias,string regime,string setupWhy,int patternDir,
                   int &agreeOut,int &ofOut,string &votesOut){
   // Existing strategies as ensemble voters; none trades alone.
   string names[8]={"smc-confluence-1.0.0","ict-silver-bullet","liquidity-stop-hunts","trend-following","supply-and-demand","breakout-momentum","mean-reversion","wyckoff-schematics"};
   double buyW=0,sellW=0;agreeOut=0;ofOut=0;votesOut="";
   bool sweep=StringFind(setupWhy,"sweep")>=0||StringFind(setupWhy,"inducement")>=0;
   bool bos=StringFind(setupWhy,"BOS")>=0||StringFind(setupWhy,"CHOCH")>=0;
   bool poi=StringFind(setupWhy,"order-block")>=0||StringFind(setupWhy,"FVG")>=0||StringFind(setupWhy,"breaker")>=0;
   for(int i=0;i<8;i++){
      bool eligible=true;
      if(names[i]=="mean-reversion"&&regime!="RANGING")eligible=false;
      if(names[i]=="breakout-momentum"&&regime!="COMPRESSION"&&regime!="EXPANSION")eligible=false;
      if((names[i]=="trend-following"||names[i]=="ict-silver-bullet")&&regime=="RANGING")eligible=false;
      if(!eligible)continue;
      int vote=0;double conf=0.5;
      if(names[i]=="liquidity-stop-hunts"||names[i]=="wyckoff-schematics")vote=sweep?bias:0;
      else if(names[i]=="supply-and-demand")vote=poi?bias:0;
      else if(names[i]=="breakout-momentum")vote=(bos&&patternDir==bias)?bias:0;
      else if(names[i]=="mean-reversion")vote=sweep?bias:0;
      else vote=(bos||poi)?bias:0;
      if(vote==0)continue;
      conf=0.6+((sweep?0.1:0)+(bos?0.1:0)+(poi?0.1:0));
      double w=conf*BrainStrategyWeight(names[i]); // suitability x rolling performance
      if(w<=0)continue;
      ofOut++;if(vote==bias)agreeOut++;
      if(vote>0)buyW+=w;else sellW+=w;
      votesOut+=names[i]+"="+(vote>0?"BUY":"SELL")+" ";
   }
   double total=buyW+sellW;
   if(total<=0||ofOut==0)return false;
   double loser=MathMin(buyW,sellW);
   if(loser/total>=0.4)return false; // strong conflict = WAIT
   return (bias>0&&buyW>sellW)||(bias<0&&sellW>buyW);
}
// Next high-impact news insight (MT5 calendar, file mode). Never fabricates:
// unavailable calendar is reported as such; entry guard stays NewsClear().
string BrainNewsInsight(string sym){
   string base=SymbolInfoString(sym,SYMBOL_CURRENCY_BASE);
   string profit=SymbolInfoString(sym,SYMBOL_CURRENCY_PROFIT);
   MqlCalendarValue values[];
   // Calendar times are trade-server time (see FileModeNewsClear).
   datetime now=TimeTradeServer();
   int count=(now>0)?CalendarValueHistory(values,now-APLUS_NEWS_BLACKOUT_SEC,now+4*3600,NULL,NULL):-1;
   if(count<0)return g_expectedAccountMode=="LIVE"?"news calendar unavailable — LIVE entries blocked":"news calendar unavailable on terminal (demo guard only)";
   if(count==0)return "no high-impact "+base+"/"+profit+" news in next 4h";
   datetime best=0;string bestName="",bestCcy="";
   for(int i=0;i<count;i++){
      MqlCalendarEvent event;if(!CalendarEventById(values[i].event_id,event))continue;
      if(event.importance!=CALENDAR_IMPORTANCE_HIGH)continue;
      MqlCalendarCountry country;if(!CalendarCountryById(event.country_id,country))continue;
      if(country.currency!=base&&country.currency!=profit)continue;
      datetime t=values[i].time;
      if(t>=now-APLUS_NEWS_BLACKOUT_SEC&&(best==0||t<best)){best=t;bestName=event.name;bestCcy=country.currency;}
   }
   if(best==0)return "no high-impact "+base+"/"+profit+" news in next 4h";
   long mins=(long)((best-now)/60);
   if(mins<=-15||mins>=15&&best>now+APLUS_NEWS_BLACKOUT_SEC)
      return "next high-impact "+bestCcy+" news in "+IntegerToString((int)mins)+"m: "+bestName;
   return "NEWS WINDOW "+bestCcy+": "+bestName+" — entries paused";
}
// Live pulse: forming M5 + M1 Homma/momentum/tick-volume proxy. Adjustment is
// bounded +/-6 and display-only; closed score gates Tier A/B entry.
double BrainLivePulse(string sym,int bias,string &hommaOut,string &momOut){
   hommaOut="forming candle";momOut="flat";
   if(bias==0)return 0;
   double adj=0;
   ENUM_TIMEFRAMES tfs[2]={PERIOD_M5,PERIOD_M1};double wts[2]={0.65,0.35};
   for(int t=0;t<2;t++){
      MqlRates r[];ArraySetAsSeries(r,true);
      if(CopyRates(sym,tfs[t],0,24,r)<24)continue;
      double atr=AtrClosed(sym,tfs[t]);if(!Finite(atr)||atr<=0)continue;
      string hn;bool opp=false;
      int h=HommaRead(r,bias>0,atr,hn,opp);
      if(t==0&&hn!="")hommaOut=hn+(opp?" (opposite forming)":" (forming M5)");
      if(opp)adj-=3.0*wts[t];else adj+=2.5*h*wts[t];
      double body=(r[0].close-r[0].open)/atr;
      double net=(r[0].close-r[5].close)/atr,path=0;
      for(int i=0;i<5;i++)path+=MathAbs(r[i].close-r[i+1].close)/atr;
      double eff=path>0?MathAbs(net)/path:0;
      double mom=bias*net;
      adj+=MathMax(-2.5,MathMin(2.5,mom*1.2))*wts[t];
      if(t==0)momOut=(mom>0.25?"expanding with bias":(mom<-0.25?"pushing against bias":"flat"))+
         " eff "+DoubleToString(eff,2)+" body "+DoubleToString(body,2)+"ATR";
      double volAvg=0;for(int i=3;i<18;i++)volAvg+=(double)r[i].tick_volume;volAvg/=15.0;
      if(volAvg>0&&(double)r[0].tick_volume>=1.5*volAvg&&bias*body>0.3)adj+=0.8*wts[t]; // tick-volume proxy only
   }
   return MathMax(-6.0,MathMin(6.0,adj));
}
string BrainCancelReason(string sym,double closedScore,double htfQ,string triggerWhy){
   if(!AplusSessionOk())return "outside London/New York session — insight only, no entry";
   if(AplusSpreadRatio(sym)>APLUS_SPREAD_MAX_RATIO)return "spread above 1.5x normal — entry cancelled until spread normalizes";
   if(StringFind(g_brainNews,"NEWS WINDOW")>=0)return g_brainNews;
   if(htfQ<0.75)return "H4/H1 not aligned enough for entry (quality "+DoubleToString(htfQ,2)+"/0.75) — watching, not forcing";
   if(closedScore<BRAIN_TIER_B_MIN)return "closed score below 70 — no forced trade; waiting sweep + CHoCH + POI retest";
   return triggerWhy;
}
string AplusScannerJson(){
   string top="[";
   for(int i=0;i<APLUS_TOP_N;i++){
      if(i)top+=",";
      top+=StringFormat("{\"symbol\":\"%s\",\"score\":%.1f,\"bias\":\"%s\",\"reason\":\"%s\"}",
         Esc(g_rankSym[i]),g_rankScore[i],g_rankBias[i]>0?"BUY":(g_rankBias[i]<0?"SELL":"—"),Esc(g_rankWhy[i]));
   }
   top+="]";
   string brain=StringFormat("{\"state\":\"%s\",\"focus_symbol\":\"%s\",\"focus_tier\":\"%s\",\"focus_score\":%.1f,\"focus_bias\":\"%s\",\"regime\":\"%s\",\"pattern\":\"%s\",\"amd\":\"%s\",\"destination\":%.5f,\"distance_to_trigger\":%.5f,\"trigger_awaited\":\"%s\",\"votes_agree\":%d,\"votes_of\":%d,\"votes\":\"%s\",\"macro\":\"%s\",\"insight\":\"%s\",\"journal_trades\":%d,\"journal_win_rate\":%.1f,\"journal_expectancy_r\":%.3f,\"journal_best\":\"%s\",\"last_close_reason\":\"%s\",\"homma\":\"%s\",\"momentum\":\"%s\",\"news\":\"%s\",\"cancel_reason\":\"%s\",\"closed_score\":%.1f,\"pulse_adj\":%.1f,\"next_check_sec\":%d,\"trigger_state\":\"%s\",\"poi_price\":%.5f,\"poi_symbol\":\"%s\",\"macro_score\":%.3f,\"macro_usd_strength\":%.3f,\"macro_gold_24h_pct\":%s,\"macro_dxy_bias\":%s}",
      Esc(g_brainState),Esc(g_focusSym),Esc(g_focusTier),g_focusScore,g_focusBias>0?"BUY":(g_focusBias<0?"SELL":"—"),
      Esc(g_brainRegime),Esc(g_brainPattern),Esc(g_brainAmd),g_focusDest,g_focusDist,Esc(g_brainTrigger),
      g_brainAgree,g_brainVoteOf,Esc(g_brainVotes),Esc(g_brainMacro),Esc(g_brainInsight),
      g_journalTrades,g_journalWinRate,g_journalExpectancy,Esc(g_journalBest),Esc(g_lastCloseReason),
      Esc(g_brainHomma),Esc(g_brainMomentum),Esc(g_brainNews),Esc(g_brainCancel),
      g_focusClosedScore,g_brainPulseAdj,g_brainNextCheckSec,Esc(g_triggerState),
      g_poiSym==g_focusSym?g_poiPrice:0,Esc(g_poiSym),g_brainMacroScore,g_brainUsdStrength,
      g_brainGoldOk?DoubleToString(g_brainGold24hPct,3):"null",
      g_brainDxyOk?IntegerToString(g_brainDxyBias):"null");
   return StringFormat("{\"status\":\"%s\",\"reason\":\"%s\",\"top\":%s,\"trades_today\":%d,\"daily_pnl\":%.2f,\"pause_reason\":\"%s\",\"threshold\":%.0f,\"universe_total\":17,\"universe_resolved\":%d,\"universe_missing\":%d,\"universe_detail\":\"%s\",\"brain\":%s}",
      Esc(g_scanStatus),Esc(g_scanReason),top,g_tradesToday,g_dailyPnl,Esc(g_pauseReason),APLUS_THRESHOLD,
      g_universeResolved,g_universeMissing,Esc(g_universeDetail),brain);
}

// ===== Pending limit at armed POI (1.0.90) =====
// One pending counts as the one open exposure. Expiry 45 min / session end;
// cancelled on invalidation (price closes through SL side), news, session
// end. Fill is reconciled by existing order/position paths; STOP cancels.
int CountOurPending(){int n=0;for(int i=OrdersTotal()-1;i>=0;i--){ulong t=OrderGetTicket(i);if(t>0&&OrderGetInteger(ORDER_MAGIC)==(long)InpMagic&&PendingType(OrderGetInteger(ORDER_TYPE)))n++;}return n;}
bool PlacePoiLimit(string sym,bool bull,double price,double sl,double tp,double riskPct,string tier){
   if(g_scanOnly||CountOurPositions()>0||CountOurPending()>0)return false;
   // Pending limits are opening orders: same gates as Place() — identity,
   // LIVE lease, running state, heartbeat, daily risk, news, spread
   // baseline, specs, verified costs and margin. No bypass path.
   if(g_state!="RUNNING"||!AccountIdentityMatches()||PhoneTradeOutcomeUnresolved())return false;
   if(g_expectedAccountMode=="LIVE"&&(g_liveAuthorizedUntil<=0||TimeGMT()>=g_liveAuthorizedUntil)){
      g_scanReason="POI limit blocked: LIVE lease absent/expired in EA";return false;}
   if(g_lastAuthenticatedBridgeUtc==0||TimeGMT()-g_lastAuthenticatedBridgeUtc>=HEARTBEAT_STALE_SECONDS)return false;
   if(!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||
      !AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT))return false;
   if(!RiskDayOK())return false;
   {string specWhy;if(!SymbolSpecsValid(sym,specWhy)){g_scanReason="POI limit specs fail closed: "+specWhy;return false;}}
   if(AplusSpreadRatio(sym)>APLUS_SPREAD_MAX_RATIO){g_scanReason="POI limit spread above baseline";return false;}
   if(!NewsClear(sym)){g_scanReason="POI limit news blocked: "+g_newsDetail;return false;}
   string poiKey="POI|"+sym+"|"+DoubleToString(price,8)+"|"+IntegerToString((long)(TimeCurrent()/3600));
   if(Seen(poiKey))return false;
   MqlTick q;if(!SymbolInfoTick(sym,q)||q.bid<=0||!QuoteFresh(sym,q))return false;
   double point=SymbolInfoDouble(sym,SYMBOL_POINT);
   long stops=(long)SymbolInfoInteger(sym,SYMBOL_TRADE_STOPS_LEVEL);
   if(point<=0)return false;
   if(bull&&(price>=q.ask-stops*point||sl>=price||tp<=price))return false;
   if(!bull&&(price<=q.bid+stops*point||sl<=price||tp>=price))return false;
   double rr=MathAbs(price-sl)>0?MathAbs(tp-price)/MathAbs(price-sl):0;
   if(rr<APLUS_MIN_RR)return false;
   {string gateWhy;if(!ForexGateMirror(sym,bull,price,sl,tp,riskPct,0.0,gateWhy)){
      g_scanReason=gateWhy;Print(gateWhy);return false;}}
   double base=MathMin(AccountInfoDouble(ACCOUNT_BALANCE),AccountInfoDouble(ACCOUNT_EQUITY));
   double loss=0;
   if(base<=0||!OrderCalcProfit(bull?ORDER_TYPE_BUY:ORDER_TYPE_SELL,sym,1.0,price,sl,loss)||loss>=0)return false;
   double commissionLot=VerifiedCommissionPerLot(sym);
   double swapLot=SwapCostPerLot(sym,bull);
   if(!Finite(commissionLot)||commissionLot<0||!Finite(swapLot)||swapLot<0){
      g_scanReason="POI limit blocked: unverified commission/swap cost";return false;}
   double spreadLot=0;
   if(!OrderCalcProfit(bull?ORDER_TYPE_BUY:ORDER_TYPE_SELL,sym,1.0,bull?q.bid:q.ask,bull?q.ask:q.bid,spreadLot)||
      !Finite(spreadLot)||spreadLot<=0)return false;
   double costLot=commissionLot+swapLot+MathAbs(spreadLot);
   double step=SymbolInfoDouble(sym,SYMBOL_VOLUME_STEP),vmin=SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN);
   double raw=(base*riskPct/100.0)/(MathAbs(loss)+costLot);
   double vol=step>0?MathFloor(raw/step)*step:0;
   vol=MathMin(vol,g_maxVolume>0?g_maxVolume:0.01);
   if(vol<vmin){g_scanReason="POI limit skipped: min lot exceeds risk cap on "+sym;return false;}
   double margin=0;
   if(!OrderCalcMargin(bull?ORDER_TYPE_BUY:ORDER_TYPE_SELL,sym,vol,price,margin)||
      !Finite(margin)||margin<0||AccountInfoDouble(ACCOUNT_MARGIN_FREE)<margin*1.25){
      g_scanReason="POI limit blocked: insufficient free margin";return false;}
   if(!Remember(poiKey))return false;
   g_sigSymbol=sym;g_sigDirection=bull?"BUY":"SELL";g_sigEntry=price;g_sigSL=sl;g_sigTP=tp;
   g_sigRequestedVolume=vol;g_sigExecutedVolume=0;g_sigExecutionState="SUBMISSION_INTENT";
   g_sigSubmittedAt=TimeGMT();
   if(!PersistOrderState()){g_scanReason="POI limit journal failed; order withheld";return false;}
   int digits=(int)SymbolInfoInteger(sym,SYMBOL_DIGITS);
   price=NormalizeDouble(price,digits);sl=NormalizeDouble(sl,digits);tp=NormalizeDouble(tp,digits);
   trade.SetExpertMagicNumber(InpMagic);trade.SetTypeFillingBySymbol(sym);
   datetime expiry=TimeCurrent()+45*60;
   bool ok=bull?trade.BuyLimit(vol,price,sym,sl,tp,ORDER_TIME_SPECIFIED,expiry,"DFX POI Tier "+tier)
               :trade.SellLimit(vol,price,sym,sl,tp,ORDER_TIME_SPECIFIED,expiry,"DFX POI Tier "+tier);
   uint rc=trade.ResultRetcode();
   if(!ok||(rc!=TRADE_RETCODE_DONE&&rc!=TRADE_RETCODE_PLACED)){
      g_scanReason="POI limit rejected retcode "+IntegerToString((int)rc)+": "+trade.ResultRetcodeDescription();
      PrintFormat("POI_LIMIT_REJECT %s rc=%u %s",sym,rc,trade.ResultRetcodeDescription());return false;}
   g_sigSymbol=sym;g_sigDirection=bull?"BUY":"SELL";g_sigEntry=price;g_sigSL=sl;g_sigTP=tp;
   g_sigOrder=(string)trade.ResultOrder();g_sigExecutionState="ORDER_SUBMITTED";
   g_tradeDest=tp;g_tradeInval=sl;g_triggerState="POI_LIMIT_PLACED";
   g_scanStatus="Waiting A+";g_brainState="Waiting Trigger";
   g_scanReason="Tier "+tier+" POI limit placed "+sym+" @ "+DoubleToString(price,digits)+" expiry 45m";
   PrintFormat("POI_LIMIT %s %s tier=%s price=%.5f sl=%.5f tp=%.5f vol=%.2f",sym,bull?"BUY":"SELL",tier,price,sl,tp,vol);
   return true;
}
bool ManagePoiPending(){
   if(CountOurPending()==0)return false;
   for(int i=OrdersTotal()-1;i>=0;i--){ulong t=OrderGetTicket(i);
      if(!t||OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic||!PendingType(OrderGetInteger(ORDER_TYPE)))continue;
      string sym=OrderGetString(ORDER_SYMBOL);
      datetime expiry=(datetime)OrderGetInteger(ORDER_TIME_EXPIRATION);
      bool cancel=false;string why="";
      if(!AplusSessionOk()){cancel=true;why="session end";}
      else if(!NewsClear(sym)){cancel=true;why="news window";}
      else if(expiry>0&&TimeCurrent()>=expiry){cancel=true;why="expiry";}
      if(cancel){trade.OrderDelete(t);g_scanReason="POI limit cancelled: "+why+" on "+sym;
         g_triggerState="IDLE";if(g_sigExecutionState=="ORDER_SUBMITTED"){g_sigExecutionState="CANCELLED_OR_EXPIRED";g_sigOrder="";}}
      else{g_scanStatus="Waiting A+";g_brainState="Waiting Trigger";
         g_scanReason="POI limit working on "+sym+" — awaiting retest fill or cancel";}
   }
   return true;
}
void Scan(){
   if(!g_startupRecoveryReady){g_state="STOPPED";g_lastError="Startup broker snapshot and persisted journals are not reconciled; new orders withheld";return;}
   if(PhoneTradeOutcomeUnresolved()){g_state="STOPPED";g_lastError="Unresolved MT5 trade result; reconcile before any new order";return;}
   if(g_state!="RUNNING"||g_lastHeartbeatAcceptedUtc==0||TimeGMT()-g_lastHeartbeatAcceptedUtc>=HEARTBEAT_STALE_SECONDS)return;
   if((g_sigExecutionState=="POSITION_SL_TIGHTENED"||g_sigExecutionState=="POSITION_SL_NOT_APPLIED")&&g_sigSubmittedAt>0&&TimeGMT()-g_sigSubmittedAt<30)return;
   if(g_sigExecutionState=="ORDER_SUBMITTED"&&CountOurPending()>0){ManagePoiPending();SetWait("","",g_scanReason);return;}
   if(g_sigOrder!=""&&g_sigExecutionState!="CLOSED_DEAL_RECONCILED"&&g_sigExecutionState!="CANCELLED_OR_EXPIRED"&&g_sigExecutionState!="REJECTED"&&g_sigExecutionState!="UNKNOWN_REQUIRES_RECONCILIATION"&&g_sigExecutionState!="FILLED_POSITION_NOT_FOUND")return;
   int trades,losses;double pnl;AplusDailyStats(trades,losses,pnl);
   g_tradesToday=trades;g_dailyPnl=pnl;g_pauseReason="";
   double dayBase=g_dayStartEquity>0?g_dayStartEquity:AccountInfoDouble(ACCOUNT_EQUITY);
   if(CountOurPositions()>=APLUS_MAX_OPEN){
      g_scanStatus="In Trade";g_brainState="In Trade Managing";
      g_scanReason="Position open — managing trade";
      g_brainInsight="In trade: managing to destination "+DoubleToString(g_tradeDest,5)+
         ", invalidation "+DoubleToString(g_tradeInval,5)+
         ". Plan C partial 50% at +2R, breakeven, trail >= +3R, news/time protection active.";
      SetWait("","",g_scanReason);return;}
   if(trades>=APLUS_MAX_TRADES_DAY||losses>=APLUS_MAX_LOSSES_DAY||(dayBase>0&&pnl<=-dayBase*APLUS_DAILY_STOP_PERCENT/100.0)){
      g_pauseReason=trades>=APLUS_MAX_TRADES_DAY?"Daily trade limit reached":(losses>=APLUS_MAX_LOSSES_DAY?"Daily stop: 2 losses":"Daily stop: -1.5% equity");
      g_scanStatus="Paused";g_brainState="Paused";g_scanReason=g_pauseReason;
      g_brainInsight="Paused: "+g_pauseReason;SetWait("","",g_pauseReason);return;
   }
   // Brain ranking: H1 bias/strength + regime/liquidity/pattern/macro,
   // re-ranked every closed M5 candle; focus pair always chosen.
   MqlRates m5probe[];ArraySetAsSeries(m5probe,true);
   // Re-rank every closed M1 (was M5: scores froze up to 5 min); trigger
   // layer below still requires closed M5 setup.
   datetime m5bar=ArraySize(g_symbols)>0&&CopyRates(g_symbols[0],PERIOD_M1,1,1,m5probe)>=1?m5probe[0].time:0;
   bool session=AplusSessionOk();
   static string rankRegime[17];static string rankPattern[17];static double rankDest[17];
   static int rankPatternDir[17];static string rankMacro[17];static double rankHtfQ[17];static double rankDiff[17];
   static double rankMacroScore[17];static double rankUsdStr[17];static double rankGold[17];static int rankDxyBias[17];static bool rankGoldOk[17];static bool rankDxyOk[17];
   if(m5bar!=g_rankCacheBar){
      g_rankCacheBar=m5bar;
      BrainJournalStats();
      double strength[];AplusStrength(strength);
      string syms[17];double scores[17];int biases[17];string whys[17];
      string regimes[17];string patterns[17];double dests[17];int pdirs[17];string macros[17];double htfQs[17];double diffs[17];double macroScores[17];double usdStrs[17];double golds[17];int dxyBiases[17];bool goldOks[17];bool dxyOks[17];
      int total=MathMin(17,ArraySize(g_symbols));
      for(int i=0;i<total;i++){
         string sym=g_symbols[i];syms[i]=sym;scores[i]=0;biases[i]=0;whys[i]="";
         regimes[i]="RANGING";patterns[i]="NONE";dests[i]=0;pdirs[i]=0;macros[i]="";htfQs[i]=0;macroScores[i]=0;usdStrs[i]=0;golds[i]=0;goldOks[i]=false;dxyBiases[i]=0;dxyOks[i]=false;
         if(!SymbolSelect(sym,true)){whys[i]="unavailable";continue;}
         MqlTick q;if(!SymbolInfoTick(sym,q)||q.bid<=0||q.ask<=q.bid||!QuoteFresh(sym,q)){
            whys[i]="stale quote — fail closed";continue;}
         string depthWhy;if(!CandleDepthOk(sym,depthWhy)){
            whys[i]="insufficient candle depth — fail closed: "+depthWhy;continue;}
         double mid=(q.bid+q.ask)/2.0;
         double htfQ=0;int bias=AplusHtfBiasGraded(sym,htfQ);
         int regimeBias=0;double regimeConf=0;
         regimes[i]=BrainRegime(sym,regimeBias,regimeConf);
         bool htfOk=(bias!=0&&htfQ>=0.75); // entry-grade HTF; graded score below still moves
         if(!htfOk)bias=regimeBias; // focus insight only; trade gate needs HTF
         double diff=0;
         if(bias!=0){
            if(!AplusIsFx(sym)){
               double mv=AplusH1MovePct(sym);
               if(mv!=EMPTY_VALUE)diff=(bias>0?mv:-mv)-AplusStrengthOf("USD",strength)*0.5*(bias>0?1:-1);
            }else diff=bias*(AplusStrengthOf(AplusBase(sym),strength)-AplusStrengthOf(AplusQuote(sym),strength));
         }
         biases[i]=bias;htfQs[i]=htfQ;diffs[i]=diff;
         double htfPts=APLUS_W_HTF*htfQ;
         double strPts=diff>0?APLUS_W_STRENGTH*MathMin(1.0,diff/2.0):0;
         double condPts=0;
         if(session)condPts+=6;
         double spreadCur=0;double spreadBase=AplusSpreadBaseline(sym,spreadCur);
         double sr=(spreadBase>0&&spreadCur>0)?spreadCur/spreadBase:99; // same fail-closed semantics as AplusSpreadRatio
         if(sr<=APLUS_SPREAD_MAX_RATIO)condPts+=5;else if(sr<=2.0)condPts+=2;
         if(NewsClear(sym))condPts+=4;
         double above,below;dests[i]=BrainLiquidityDest(sym,bias,mid,above,below);
         double pqual=0,pbound=0;patterns[i]=BrainPattern(sym,pdirs[i],pqual,pbound);
         double brainAdj=0;
         if(pdirs[i]==bias&&bias!=0&&dests[i]>0)brainAdj+=5.0*pqual; // pattern+HTF+destination bonus
         string macroLabel;double gold24h=0;bool goldOk=false;int dxyBias=0;bool dxyOk=false;
         double usdStr=AplusStrengthOf("USD",strength);
         double macro=BrainMacro(sym,bias,diff,macroLabel,usdStr,gold24h,goldOk,dxyBias,dxyOk);
         macros[i]=macroLabel;macroScores[i]=macro;usdStrs[i]=usdStr;
         golds[i]=gold24h;goldOks[i]=goldOk;dxyBiases[i]=dxyBias;dxyOks[i]=dxyOk;
         brainAdj+=3.0*macro;
         if(regimes[i]=="TRENDING"||regimes[i]=="EXPANSION")brainAdj+=2.0*regimeConf;
         scores[i]=MathMin(60.0,htfPts+strPts+condPts+brainAdj); // calibration: base max60 + trigger25 + POI15 = 100
         if(!htfOk)scores[i]=MathMin(scores[i],58.0); // weak HTF cannot reach Tier B on base alone
         if(diff<=0)scores[i]=MathMin(scores[i],54.0);
         whys[i]=StringFormat("%s %s dest %.5f HTF %.1f/25 strength %.1f/20 conditions %.0f/15 brain %.1f base %.1f spreadRatio %.2f spreadCur %.1f spreadBase %.1f diff %.2f",
            regimes[i],patterns[i],dests[i],htfPts,strPts,condPts,brainAdj,scores[i],sr,spreadCur,spreadBase,diff);
         PrintFormat("BRAIN_SCAN %s bias=%d score=%.1f %s amd=%s macro=%s",sym,bias,scores[i],whys[i],BrainAmd(sym),macroLabel);
      }
      for(int a=0;a<total;a++)for(int b=a+1;b<total;b++)if(scores[b]>scores[a]){
         double ts=scores[a];scores[a]=scores[b];scores[b]=ts;
         string ty=syms[a];syms[a]=syms[b];syms[b]=ty;
         int tb=biases[a];biases[a]=biases[b];biases[b]=tb;
         string tw=whys[a];whys[a]=whys[b];whys[b]=tw;
         string tr=regimes[a];regimes[a]=regimes[b];regimes[b]=tr;
         string tp2=patterns[a];patterns[a]=patterns[b];patterns[b]=tp2;
         double td=dests[a];dests[a]=dests[b];dests[b]=td;
         int tpd=pdirs[a];pdirs[a]=pdirs[b];pdirs[b]=tpd;
         string tm=macros[a];macros[a]=macros[b];macros[b]=tm;
         double tms=macroScores[a];macroScores[a]=macroScores[b];macroScores[b]=tms;
         double tus=usdStrs[a];usdStrs[a]=usdStrs[b];usdStrs[b]=tus;
         double tgo=golds[a];golds[a]=golds[b];golds[b]=tgo;
         bool tgk=goldOks[a];goldOks[a]=goldOks[b];goldOks[b]=tgk;
         int tdb=dxyBiases[a];dxyBiases[a]=dxyBiases[b];dxyBiases[b]=tdb;
         bool tdk=dxyOks[a];dxyOks[a]=dxyOks[b];dxyOks[b]=tdk;
         double tq=htfQs[a];htfQs[a]=htfQs[b];htfQs[b]=tq;
         double tdf=diffs[a];diffs[a]=diffs[b];diffs[b]=tdf;
      }
      for(int i=0;i<APLUS_TOP_N;i++){
         g_rankSym[i]=i<total?syms[i]:"";g_rankScore[i]=i<total?scores[i]:0;
         g_rankBias[i]=i<total?biases[i]:0;g_rankWhy[i]=i<total?whys[i]:"";
         rankRegime[i]=i<total?regimes[i]:"";rankPattern[i]=i<total?patterns[i]:"NONE";
         rankDest[i]=i<total?dests[i]:0;rankPatternDir[i]=i<total?pdirs[i]:0;
         rankMacro[i]=i<total?macros[i]:"";rankHtfQ[i]=i<total?htfQs[i]:0;rankDiff[i]=i<total?diffs[i]:0;
         rankMacroScore[i]=i<total?macroScores[i]:0;rankUsdStr[i]=i<total?usdStrs[i]:0;
         rankGold[i]=i<total?golds[i]:0;rankDxyBias[i]=i<total?dxyBiases[i]:0;
         rankGoldOk[i]=i<total?goldOks[i]:false;rankDxyOk[i]=i<total?dxyOks[i]:false;
      }
      // Focus pair with 5-point hysteresis.
      int focusIdx=0;
      if(g_focusSym!=""&&total>0){
         for(int i=0;i<total;i++)if(syms[i]==g_focusSym&&scores[0]-scores[i]<BRAIN_FOCUS_SWITCH_POINTS)focusIdx=i;
      }
      if(total>0){
         g_focusSym=syms[focusIdx];g_focusScore=scores[focusIdx];g_focusBias=biases[focusIdx];
         g_brainRegime=regimes[focusIdx];g_brainPattern=patterns[focusIdx];
         g_focusDest=dests[focusIdx];g_brainMacro=macros[focusIdx];
         g_brainMacroScore=macroScores[focusIdx];g_brainUsdStrength=usdStrs[focusIdx];
         g_brainGold24hPct=golds[focusIdx];g_brainGoldOk=goldOks[focusIdx];
         g_brainDxyBias=dxyBiases[focusIdx];g_brainDxyOk=dxyOks[focusIdx];
         g_brainAmd=BrainAmd(g_focusSym);g_brainNews=BrainNewsInsight(g_focusSym);
         {string hl,ml;g_brainPulseAdj=BrainLivePulse(g_focusSym,g_focusBias,hl,ml);
          g_brainHomma=hl;g_brainMomentum=ml;g_brainPulseAt=TimeGMT();
          g_focusClosedScore=g_focusScore;
          g_brainCancel=BrainCancelReason(g_focusSym,g_focusScore,htfQs[focusIdx],g_brainTrigger);}
         MqlTick fq;double fmid=SymbolInfoTick(g_focusSym,fq)?(fq.bid+fq.ask)/2.0:0;
         g_focusDist=g_focusDest>0&&fmid>0?MathAbs(g_focusDest-fmid):0;
         g_focusTier=g_focusScore>=APLUS_THRESHOLD?"A":(g_focusScore>=BRAIN_TIER_B_MIN?"B":"WATCH");
         g_brainTrigger="sweep of opposing liquidity + M5 CHoCH + POI retest toward "+
            DoubleToString(g_focusDest,5);
         g_brainInsight=StringFormat("Focus: %s (Tier %s, %.0f). %s, bias %s, destination %.5f, %s, %s. Waiting: %s.",
            g_focusSym,g_focusTier,g_focusScore,g_brainRegime,
            g_focusBias>0?"buy":(g_focusBias<0?"sell":"neutral"),g_focusDest,
            g_brainPattern,g_brainAmd,g_brainTrigger);
         static datetime lastJournalBar=0;
         if(m5bar!=lastJournalBar){lastJournalBar=m5bar;
            MqlDateTime jx;TimeToStruct(TimeGMT(),jx);
            BrainJournalAppend(g_focusSym,g_brainRegime,g_brainPattern,g_focusScore,g_focusTier,
               g_strategy,(jx.hour>=8&&jx.hour<12)?"London":((jx.hour>=13&&jx.hour<17)?"New York":"Off-session"),
               "",g_brainInsight);}
      }
   }
   g_scanStatus="Scanning";g_brainState="Focus Watch";
   g_scanReason="Scanning — no A+ setup";
   if(TimeCurrent()<g_cooldownUntil){
      g_brainState="Closed-Rescanning";g_scanReason="Cooldown after close — rescanning all pairs";
      SetWait("","",g_scanReason);return;}
   if(!session){g_scanStatus="Waiting A+";g_brainState="Waiting Trigger";
      g_scanReason="Waiting for London/New York session";SetWait("","",g_scanReason);return;}
   // M5 trigger layer: top 3 only, closed M5 candle.
   double bestScore=-1;string bestSym="";bool bestBull=false;string bestTier="";double bestRisk=APLUS_RISK_PERCENT;
   double bestEn=0,bestSl=0,bestTp=0,bestDest=0;datetime bestBt=0;string bestKey="",bestWhy="";
   for(int i=0;i<APLUS_TOP_N;i++){
      string sym=g_rankSym[i];if(sym==""||g_rankBias[i]==0)continue;
      if(sym==g_lossBlockSym&&TimeCurrent()<g_lossBlockUntil)continue;
      if(g_fileBridge)WriteClaimFile();
      string why;bool bull=false;double en=0,sl=0,tp=0;datetime bt=0; // FindSmcIctSetup sets bull only after BOS; never read it uninitialized
      bool setup=FindSmcIctSetup(sym,PERIOD_M5,bull,en,sl,tp,why,bt,false);
      // Granular partial credit from the exact setup detail so the score
      // moves as confluences appear/disappear on each closed M5 candle.
      double trigPts=0,poiPts=0;
      // Structured partial credit (calibration): same-direction only, and
      // never for a "waiting X" state — substring credit for missing BOS /
      // missing discount was inflating scores. Pre-setup cap 25 total.
      bool dirMatch=(bull==(g_rankBias[i]>0));
      if(setup&&dirMatch){trigPts=APLUS_W_TRIGGER;poiPts=APLUS_W_POI;}
      else if(dirMatch&&StringFind(why,"waiting BOS")<0&&StringFind(why,"insufficient")<0&&StringFind(why,"stale")<0){
         if(StringFind(why,"BOS displacement")>=0||StringFind(why,"CHOCH displacement")>=0)trigPts+=10;
         if(StringFind(why,"liquidity-sweep")>=0||StringFind(why,"inducement")>=0)trigPts+=7;
         if(StringFind(why,"wick-rejection")>=0)trigPts+=4;
         if(StringFind(why,"vetoes")<0&&(StringFind(why,"engulfing")>=0||StringFind(why,"hammer")>=0||StringFind(why,"star")>=0||StringFind(why,"soldiers")>=0||StringFind(why,"crows")>=0))trigPts+=4;
         if(StringFind(why,"waiting POI")>=0)trigPts=MathMax(trigPts,15); // sweep+BOS done, awaiting retest
         if(StringFind(why,"FVG/CE-mitigation")>=0)poiPts+=8;
         else if(StringFind(why,"FVG")>=0)poiPts+=4;
         if(StringFind(why,"order-block retest")>=0||StringFind(why,"breaker")>=0)poiPts+=8;
         else if(StringFind(why,"order-block")>=0)poiPts+=4;
         if(StringFind(why,"waiting discount")<0&&(StringFind(why," discount")>=0||StringFind(why," premium")>=0))poiPts+=3;
         trigPts=MathMin(APLUS_W_TRIGGER,trigPts);poiPts=MathMin(APLUS_W_POI,poiPts);
         if(trigPts+poiPts>25){double k=25.0/(trigPts+poiPts);trigPts*=k;poiPts*=k;}
      }
      double total=MathMin(100.0,g_rankScore[i]+trigPts+poiPts); // closed-candle score gates entry
      if(sym==g_focusSym){
         g_focusClosedScore=total;
         string hommaLive,momLive;
         g_brainPulseAdj=BrainLivePulse(sym,g_rankBias[i],hommaLive,momLive);
         g_brainHomma=hommaLive;g_brainMomentum=momLive;g_brainPulseAt=TimeGMT();
         MqlRates m5now[];ArraySetAsSeries(m5now,true);
         g_brainNextCheckSec=CopyRates(sym,PERIOD_M5,0,1,m5now)>=1?
            (int)MathMax(0,300-(TimeCurrent()-m5now[0].time)):0;
         g_brainNews=BrainNewsInsight(sym);
         g_brainCancel=BrainCancelReason(sym,total,rankHtfQ[i],setup?"trigger present — final guards":why);
         g_focusScore=MathMax(0.0,MathMin(100.0,total+g_brainPulseAdj)); // live display score
         g_focusTier=total>=APLUS_THRESHOLD?"A":(total>=BRAIN_TIER_B_MIN?"B":"WATCH");
         g_brainTrigger=setup?"trigger present — final guards":why;
         g_brainInsight=StringFormat("Focus: %s (Tier %s, live %.0f / closed %.0f). %s, bias %s, destination %.5f, %s, %s. Homma: %s. Momentum: %s. News: %s. Cancel/wait: %s. Next M5 close in %ds.",
            g_focusSym,g_focusTier,g_focusScore,total,g_brainRegime,
            g_focusBias>0?"buy":(g_focusBias<0?"sell":"neutral"),g_focusDest,
            g_brainPattern,g_brainAmd,g_brainHomma,g_brainMomentum,g_brainNews,g_brainCancel,g_brainNextCheckSec);
      }
      PrintFormat("BRAIN_TRIGGER %s setup=%s score=%.1f base=%.1f trig=%.1f poi=%.1f tier=%s %s",sym,setup?"true":"false",total,g_rankScore[i],trigPts,poiPts,
         total>=APLUS_THRESHOLD?"A":(total>=BRAIN_TIER_B_MIN?"B":"WATCH"),why);
      if(!setup){
         // Armed POI -> pending limit captures retest between M5 closes.
         if(dirMatch&&StringFind(why,"waiting POI")>=0&&total>=BRAIN_TIER_B_MIN&&
            rankHtfQ[i]>=0.75&&rankDiff[i]>0&&AplusSessionOk()&&NewsClear(sym)&&
            AplusSpreadRatio(sym)<=APLUS_SPREAD_MAX_RATIO&&g_poiSym==sym&&g_poiPrice>0){
            string ptier=total>=APLUS_THRESHOLD?"A":"B";
            double prisk=ptier=="A"?APLUS_RISK_PERCENT:BRAIN_TIER_B_RISK;
            if(PlacePoiLimit(sym,bull,g_poiPrice,g_poiSl,g_poiTp,prisk,ptier))return;
         }
         continue;}
      if(bull!=(g_rankBias[i]>0))continue;
      if(rankHtfQ[i]<0.75){g_scanReason="H4/H1 alignment too weak on "+sym+" — entry cancelled, watching";continue;}
      if(rankDiff[i]<=0){g_scanReason="Currency strength differential against "+sym+" — entry cancelled";continue;}
      if(!AplusSessionOk())continue;
      if(AplusSpreadRatio(sym)>APLUS_SPREAD_MAX_RATIO){g_scanReason="Spread too wide on "+sym;continue;}
      if(!NewsClear(sym)){g_scanReason="News window — waiting";continue;}
      double rr=MathAbs(en-sl)>0?MathAbs(tp-en)/MathAbs(en-sl):0;
      if(rr<APLUS_MIN_RR)continue;
      // Ensemble: existing strategies vote; strong conflict = WAIT.
      int agree=0,of=0;string votes="";
      bool ens=BrainEnsemble(sym,g_rankBias[i],rankRegime[i],why,rankPatternDir[i],agree,of,votes);
      if(sym==g_focusSym){g_brainAgree=agree;g_brainVoteOf=of;g_brainVotes=votes;}
      if(!ens){g_scanReason="Ensemble conflict on "+sym+" — WAIT";continue;}
      string tier="";double riskPct=0;
      if(total>=APLUS_THRESHOLD){tier="A";riskPct=APLUS_RISK_PERCENT;}
      else if(total>=BRAIN_TIER_B_MIN){
         // Tier B: focus pair only, ALL confirmations, half risk, 1/day.
         bool sweep=StringFind(why,"sweep")>=0||StringFind(why,"inducement")>=0;
         bool bos=StringFind(why,"BOS")>=0||StringFind(why,"CHOCH")>=0;
         bool poi=StringFind(why,"order-block")>=0||StringFind(why,"FVG")>=0||StringFind(why,"breaker")>=0;
         bool regimeOk=(rankRegime[i]=="TRENDING"||rankRegime[i]=="EXPANSION"||rankRegime[i]=="REVERSAL-RISK");
         double destRr=MathAbs(en-sl)>0?MathAbs(tp-en)/MathAbs(en-sl):0; // destination = liquidity TP, not nearest pool
         string tbKey=DayKey()+"_TIERB";
         int tbUsed=GlobalVariableCheck(tbKey)?(int)GlobalVariableGet(tbKey):0;
         if(sym!=g_focusSym||!sweep||!bos||!poi||!regimeOk||destRr<APLUS_MIN_RR||tbUsed>=1){
            g_scanReason="Tier B "+sym+" "+DoubleToString(total,0)+" waiting full confirmations";continue;}
         tier="B";riskPct=BRAIN_TIER_B_RISK;
      }else{g_scanReason="Focus Watch — "+g_focusSym+" below 70, no forced trade";continue;}
      string key=SignalKey(sym,PERIOD_M5,bt);
      if(Seen(key))continue;
      if(total>bestScore){bestScore=total;bestSym=sym;bestBull=bull;bestEn=en;bestSl=sl;bestTp=tp;
         bestBt=bt;bestKey=key;bestWhy=why;bestTier=tier;bestRisk=riskPct;bestDest=rankDest[i];}
   }
   if(bestSym==""){g_brainState="Waiting Trigger";SetWait("","",g_scanReason);return;}
   g_scanStatus="In Trade";g_brainState="In Trade Managing";
   g_scanReason="Tier "+bestTier+" setup "+bestSym+" score "+DoubleToString(bestScore,0);
   g_riskPercent=bestRisk;g_dailyLossPercent=APLUS_DAILY_STOP_PERCENT;g_maxConcurrent=APLUS_MAX_OPEN;
   g_sigSymbol=bestSym;g_sigTf="M5";g_sigDirection=bestBull?"BUY":"SELL";
   g_sigEntry=bestEn;g_sigActualEntry=0;g_sigSubmittedAt=0;g_sigOpenedAt=0;
   g_sigSL=bestSl;g_sigTP=bestTp;g_sigRisk=bestRisk;
   g_sigRationale="Tier "+bestTier+" "+bestSym+" score "+DoubleToString(bestScore,0)+" "+bestWhy+" votes "+g_brainVotes;
   g_sigConfidence=bestScore;
   g_tradeDest=bestTp; // destination close only at liquidity TP (>=2R), never nearest poolg_tradeInval=bestSl;
   PrintFormat("BRAIN_ORDER %s %s tier=%s score=%.1f risk=%.2f entry=%.5f sl=%.5f tp=%.5f dest=%.5f",
      bestSym,bestBull?"BUY":"SELL",bestTier,bestScore,bestRisk,bestEn,bestSl,bestTp,g_tradeDest);
   bool accepted=Place(bestSym,PERIOD_M5,bestBull,bestEn,bestSl,bestTp,bestBt,bestKey,true); // preserve liquidity TP
   if(accepted&&bestTier=="B"){string tbKey=DayKey()+"_TIERB";
      GlobalVariableSet(tbKey,(GlobalVariableCheck(tbKey)?GlobalVariableGet(tbKey):0)+1);GlobalVariablesFlush();}
   if(!accepted){g_sigState="REJECTED";g_sigRationale=g_lastReason;g_sigRetcode=IntegerToString((int)trade.ResultRetcode());g_sigDeal=(string)trade.ResultDeal();
      g_scanStatus="Scanning";g_brainState="Waiting Trigger";g_scanReason=g_lastReason;}
}
bool Ack(string id,string outcome,string msg,string resultJson){if(resultJson==""){for(int i=0;i<ArraySize(g_processed);i++)if(g_processed[i]==id){resultJson=g_ackResults[i];break;}}if(resultJson=="")resultJson="[]";string b=StringFormat("{\"outcome\":\"%s\",\"state\":\"%s\",\"message\":\"%s\",\"results\":%s}",outcome,g_state,Esc(msg),resultJson);string response=Api("POST","/v1/terminal/commands/"+id+"/ack",b);return response!=""&&StringFind(response,"\"acknowledged\":true")>=0;}
bool SaveCursor(){return AtomicWrite("DestinedFX_cursor.txt",IntegerToString(g_cursor));}
bool PersistProcessed(){string text="";for(int i=0;i<ArraySize(g_processed);i++)text+=g_processed[i]+"|"+g_ackOutcomes[i]+"|"+g_ackMessages[i]+"|"+g_ackResults[i]+"\n";return AtomicWrite("DestinedFX_processed.txt",text);}
string OperationFile(){return StringFormat("DestinedFX_ops_%I64d_%d.txt",AccountInfoInteger(ACCOUNT_LOGIN),ServerHash());}
bool PersistOperations(){string text="";for(int i=0;i<ArraySize(g_opRequest);i++)text+=g_opRequest[i]+"|"+g_opAction[i]+"|"+g_opTicket[i]+"|"+g_opStatus[i]+"|"+g_opPhase[i]+"|"+g_opMessage[i]+"|"+(string)g_opStarted[i]+"\n";return AtomicWrite(OperationFile(),text);}
void LoadOperations(){
   string text,path=OperationFile();
   if(!FileIsExist(path)&&!FileIsExist(path+".bak")&&!FileIsExist(path+".tmp"))return;
   if(!ReadJournalRecovered(path,text)){g_state="STOPPED";g_lastError="Operation journal is missing, corrupt, truncated or unrecoverable; trading disabled for manual recovery";return;}
   string rows[];int total=StringSplit(text,'\n',rows);
   for(int r=0;r<total&&ArraySize(g_opRequest)<5000;r++){string row=Trim(rows[r]),p[];if(row=="")continue;StringSplit(row,'|',p);if(ArraySize(p)<7){g_state="STOPPED";g_lastError="Operation journal contains a malformed record; manual recovery required";return;}int n=ArraySize(g_opRequest);ArrayResize(g_opRequest,n+1);ArrayResize(g_opAction,n+1);ArrayResize(g_opTicket,n+1);ArrayResize(g_opStatus,n+1);ArrayResize(g_opPhase,n+1);ArrayResize(g_opMessage,n+1);ArrayResize(g_opStarted,n+1);g_opRequest[n]=p[0];g_opAction[n]=p[1];g_opTicket[n]=p[2];g_opStatus[n]=p[3];g_opPhase[n]=p[4];g_opMessage[n]=p[5];g_opStarted[n]=(datetime)StringToInteger(p[6]);}
}
int OperationIndex(string request,string ticket){for(int i=0;i<ArraySize(g_opRequest);i++)if(g_opRequest[i]==request&&g_opTicket[i]==ticket)return i;return -1;}
int AddOperation(string request,string action,string ticket,datetime started){int n=ArraySize(g_opRequest);ArrayResize(g_opRequest,n+1);ArrayResize(g_opAction,n+1);ArrayResize(g_opTicket,n+1);ArrayResize(g_opStatus,n+1);ArrayResize(g_opPhase,n+1);ArrayResize(g_opMessage,n+1);ArrayResize(g_opStarted,n+1);g_opRequest[n]=request;g_opAction[n]=action;g_opTicket[n]=ticket;g_opStatus[n]="UNKNOWN";g_opPhase[n]="IN_PROGRESS";g_opMessage[n]="Operation persisted before broker call";g_opStarted[n]=started;return n;}
void LoadState(){
   string text,path;g_terminalToken=ReadToken();
   path="DestinedFX_cursor.txt";
   if(FileIsExist(path)||FileIsExist(path+".bak")||FileIsExist(path+".tmp")){if(!ReadJournalRecovered(path,text)){g_state="STOPPED";g_lastError="Cursor journal is missing, corrupt, truncated or unrecoverable; manual recovery required";return;}g_cursor=(int)StringToInteger(Trim(text));}
   path="DestinedFX_processed.txt";
   if(FileIsExist(path)||FileIsExist(path+".bak")||FileIsExist(path+".tmp")){if(!ReadJournalRecovered(path,text)){g_state="STOPPED";g_lastError="Processed-command journal is missing, corrupt, truncated or unrecoverable; manual recovery required";return;}string rows[];int total=StringSplit(text,'\n',rows);for(int r=0;r<total&&ArraySize(g_processed)<1000;r++){string row=Trim(rows[r]),parts[];if(row=="")continue;StringSplit(row,'|',parts);if(ArraySize(parts)<4){g_state="STOPPED";g_lastError="Processed-command journal contains a malformed record; manual recovery required";return;}int n=ArraySize(g_processed);ArrayResize(g_processed,n+1);ArrayResize(g_ackOutcomes,n+1);ArrayResize(g_ackMessages,n+1);ArrayResize(g_ackResults,n+1);g_processed[n]=parts[0];g_ackOutcomes[n]=parts[1];g_ackMessages[n]=parts[2];g_ackResults[n]=parts[3];}}
   path=SeenFile();
   if(FileIsExist(path)||FileIsExist(path+".bak")||FileIsExist(path+".tmp")){if(!ReadJournalRecovered(path,text)){g_state="STOPPED";g_lastError="Signal deduplication journal is missing, corrupt, truncated or unrecoverable; manual recovery required";return;}string rows[];int total=StringSplit(text,'\n',rows);for(int r=0;r<total&&ArraySize(g_seenSignals)<1000;r++){string k=Trim(rows[r]);if(k=="")continue;if(StringFind(k,"|")<=0){g_state="STOPPED";g_lastError="Signal deduplication journal contains a malformed record; manual recovery required";return;}int n=ArraySize(g_seenSignals);ArrayResize(g_seenSignals,n+1);g_seenSignals[n]=k;}}
   LoadOrderState();LoadOperations();if(g_state!="STOPPED")g_state="READY";g_journalsLoaded=(g_lastError=="");g_startupRecoveryReady=false;
}
bool TicketTextToUlong(string text,ulong &value){if(text==""||StringLen(text)>20||StringGetCharacter(text,0)=='0')return false;for(int i=0;i<StringLen(text);i++)if(StringGetCharacter(text,i)<'0'||StringGetCharacter(text,i)>'9')return false;if(StringLen(text)==20&&StringCompare(text,"18446744073709551615")>0)return false;value=0;for(int j=0;j<StringLen(text);j++)value=value*10+(ulong)(StringGetCharacter(text,j)-'0');return value>0;}
bool ParseTicketArray(string obj,string &texts[],ulong &ids[]){string a=JArray(obj,"tickets");if(a=="")return false;int n=StringLen(a),p=StringFind(a,"[")+1;ArrayResize(texts,0);ArrayResize(ids,0);while(p<n){while(p<n&&(StringGetCharacter(a,p)==' '||StringGetCharacter(a,p)=='\t'||StringGetCharacter(a,p)=='\r'||StringGetCharacter(a,p)=='\n'))p++;if(p<n&&StringGetCharacter(a,p)==']')return ArraySize(ids)>0;if(p>=n||StringGetCharacter(a,p)!='"')return false;int b=++p;while(p<n&&StringGetCharacter(a,p)!='"')p++;if(p>=n)return false;string t=StringSubstr(a,b,p-b);ulong v;if(!TicketTextToUlong(t,v))return false;for(int q=0;q<ArraySize(ids);q++)if(ids[q]==v)return false;int z=ArraySize(ids);ArrayResize(ids,z+1);ArrayResize(texts,z+1);ids[z]=v;texts[z]=t;p++;while(p<n&&(StringGetCharacter(a,p)==' '||StringGetCharacter(a,p)=='\t'||StringGetCharacter(a,p)=='\r'||StringGetCharacter(a,p)=='\n'))p++;if(p<n&&StringGetCharacter(a,p)==','){p++;continue;}if(p<n&&StringGetCharacter(a,p)==']')return true;return false;}return false;}
bool ValidIsoUtc(string s){if(StringLen(s)!=20||StringGetCharacter(s,4)!='-'||StringGetCharacter(s,7)!='-'||StringGetCharacter(s,10)!='T'||StringGetCharacter(s,13)!=':'||StringGetCharacter(s,16)!=':'||StringGetCharacter(s,19)!='Z')return false;for(int i=0;i<StringLen(s);i++)if(i!=4&&i!=7&&i!=10&&i!=13&&i!=16&&i!=19&&(StringGetCharacter(s,i)<'0'||StringGetCharacter(s,i)>'9'))return false;int year=(int)StringToInteger(StringSubstr(s,0,4)),mo=(int)StringToInteger(StringSubstr(s,5,2)),day=(int)StringToInteger(StringSubstr(s,8,2)),hh=(int)StringToInteger(StringSubstr(s,11,2)),mm=(int)StringToInteger(StringSubstr(s,14,2)),ss=(int)StringToInteger(StringSubstr(s,17,2));if(mo<1||mo>12||hh>23||mm>59||ss>59)return false;int mdays=mo==2?((year%4==0&&(year%100!=0||year%400==0))?29:28):((mo==4||mo==6||mo==9||mo==11)?30:31);return year>=1970&&day>=1&&day<=mdays;}
bool FreshSafeCommand(string obj,string action,string &why){if(!AccountIdentityMatches()){why="Actual expected login, server, or account mode mismatch";return false;}if(!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){why="Terminal connectivity or trade permission check failed";return false;}if(g_lastHeartbeatAcceptedUtc==0||TimeGMT()-g_lastHeartbeatAcceptedUtc>=HEARTBEAT_STALE_SECONDS||TimeGMT()-g_lastAuthenticatedBridgeUtc>=HEARTBEAT_STALE_SECONDS){why="Fresh authenticated heartbeat or poll unavailable";return false;}string account=JStr(obj,"account_login",JStr(obj,"account_id",""));if(account==""||account!=StringFormat("%I64d",AccountInfoInteger(ACCOUNT_LOGIN))){why="Command account_login does not match the actual current account";return false;}string expiry=JStr(obj,"expires_at","");if(!ValidIsoUtc(expiry)||StringCompare(expiry,IsoUtc(TimeGMT()))<=0){why="Command expiration is missing, invalid, or expired";return false;}string issued=JStr(obj,"issued_at",JStr(obj,"created_at",""));if(issued!=""&&(!ValidIsoUtc(issued)||StringCompare(issued,IsoUtc(TimeGMT()))>0||StringCompare(issued,IsoUtc(TimeGMT()-HEARTBEAT_STALE_SECONDS))<0)){why="Command issue timestamp is invalid, stale, or in the future";return false;}if((action=="CLOSE_ALL")&&JStr(obj,"confirmation","")==""){why="CLOSE_ALL confirmation token is missing";return false;}return true;}
bool HasPositionIdentifier(ulong id,ulong &ticket){for(int i=PositionsTotal()-1;i>=0;i--){ulong t=PositionGetTicket(i);if(t>0&&(ulong)PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic&&(ulong)PositionGetInteger(POSITION_IDENTIFIER)==id){ticket=(ulong)PositionGetInteger(POSITION_TICKET);return true;}}return false;} // magic scope: manual/other-EA positions are never Bot close targets
bool HasPendingTicket(ulong id){if(!OrderSelect(id))return false;return PendingType(OrderGetInteger(ORDER_TYPE))&&OrderGetInteger(ORDER_MAGIC)==(long)InpMagic;}
bool ExactPendingSet(string action,ulong &ids[]){if(action=="CANCEL_PENDING_SELECTED"){for(int j=0;j<ArraySize(ids);j++)if(!HasPendingTicket(ids[j]))return false;return true;}int count=0;for(int i=OrdersTotal()-1;i>=0;i--){ulong t=OrderGetTicket(i);if(!t||!PendingType(OrderGetInteger(ORDER_TYPE))||OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic)continue;bool found=false;for(int j=0;j<ArraySize(ids);j++)if(ids[j]==t)found=true;if(!found)return false;count++;}return count==ArraySize(ids);}
bool ExactPositionSet(ulong &ids[],bool allPositions){if(!allPositions){for(int j=0;j<ArraySize(ids);j++){ulong ticket=0;if(!HasPositionIdentifier(ids[j],ticket))return false;}return true;}int count=0;for(int i=PositionsTotal()-1;i>=0;i--){ulong t=PositionGetTicket(i);if(!t||(ulong)PositionGetInteger(POSITION_MAGIC)!=(ulong)InpMagic)continue;ulong identifier=(ulong)PositionGetInteger(POSITION_IDENTIFIER);bool found=false;for(int j=0;j<ArraySize(ids);j++)if(ids[j]==identifier)found=true;if(!found)return false;count++;}return count==ArraySize(ids);}
bool CurrentPositionsWithinSnapshot(ulong &ids[]){for(int i=PositionsTotal()-1;i>=0;i--){ulong t=PositionGetTicket(i);if(!t||(ulong)PositionGetInteger(POSITION_MAGIC)!=(ulong)InpMagic)continue;ulong identifier=(ulong)PositionGetInteger(POSITION_IDENTIFIER);bool found=false;for(int j=0;j<ArraySize(ids);j++)if(ids[j]==identifier)found=true;if(!found)return false;}return true;}
bool RecentExitDeal(ulong positionId){if(!HistorySelect(TimeCurrent()-86400*30,TimeCurrent()))return false;for(int i=HistoryDealsTotal()-1;i>=0;i--){ulong d=HistoryDealGetTicket(i);if(!d||(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID)!=positionId)continue;long e=HistoryDealGetInteger(d,DEAL_ENTRY);if(e==DEAL_ENTRY_OUT||e==DEAL_ENTRY_OUT_BY||e==DEAL_ENTRY_INOUT)return true;}return false;}
void ReconcileOperation(int i){if(i<0||i>=ArraySize(g_opRequest)||g_opPhase[i]=="TERMINAL")return;ulong id=0;if(!TicketTextToUlong(g_opTicket[i],id))return;if(StringFind(g_opAction[i],"CANCEL_")==0){if(!HistoryOrderSelect(id))return;ENUM_ORDER_STATE st=(ENUM_ORDER_STATE)HistoryOrderGetInteger(id,ORDER_STATE);if(st==ORDER_STATE_CANCELED){g_opStatus[i]="APPLIED";g_opPhase[i]="TERMINAL";g_opMessage[i]="Broker order history confirms cancellation";}else if(st==ORDER_STATE_FILLED||st==ORDER_STATE_REJECTED||st==ORDER_STATE_EXPIRED){g_opStatus[i]="REJECTED";g_opPhase[i]="TERMINAL";g_opMessage[i]=st==ORDER_STATE_FILLED?"Broker order history reports filled before cancellation; cancellation not applied":"Broker order history reports rejected or expired, not cancelled";}}else{ulong currentTicket=0;bool current=HasPositionIdentifier(id,currentTicket);if(!current&&RecentExitDeal(id)&&g_lastHeartbeatAcceptedUtc>g_opStarted[i]&&TimeGMT()-g_lastHeartbeatAcceptedUtc<HEARTBEAT_STALE_SECONDS){g_opStatus[i]="APPLIED";g_opPhase[i]="TERMINAL";g_opMessage[i]="Fresh authenticated heartbeat and recent broker exit deal confirm position closure";}}if(g_opPhase[i]=="TERMINAL")PersistOperations();}
string OperationResults(string request){string r="[";bool first=true;for(int i=0;i<ArraySize(g_opRequest);i++)if(g_opRequest[i]==request){ReconcileOperation(i);if(!first)r+=",";first=false;r+="{\"ticket\":\""+Esc(g_opTicket[i])+"\",\"status\":\""+g_opStatus[i]+"\",\"message\":\""+Esc(g_opMessage[i])+"\"}";}return r+"]";}
string RejectedTicketResults(string &labels[],string why){string r="[";for(int i=0;i<ArraySize(labels);i++){if(i)r+=",";r+="{\"ticket\":\""+Esc(labels[i])+"\",\"status\":\"REJECTED\",\"message\":\""+Esc(why)+"\"}";}return r+"]";}
void ExecuteTicketOperation(string request,string action,string obj,string &outcome,string &msg,string &results){outcome="REJECTED";string why,labels[];ulong ids[];results="[]";if(!ParseTicketArray(obj,labels,ids)){msg="tickets must be a non-empty array of unique canonical positive unsigned 64-bit decimal strings";return;}bool journalFound=false;for(int jt=0;jt<ArraySize(ids);jt++)if(OperationIndex(request,labels[jt])>=0)journalFound=true;if(journalFound){for(int jt=0;jt<ArraySize(ids);jt++){int oi=OperationIndex(request,labels[jt]);if(oi<0){oi=AddOperation(request,action,labels[jt],TimeGMT());g_opStatus[oi]="REJECTED";g_opPhase[oi]="TERMINAL";g_opMessage[oi]="Incomplete prior operation journal; this ticket was never submitted";PersistOperations();}else ReconcileOperation(oi);}results=OperationResults(request);bool unresolved=false,applied=true;for(int jt=0;jt<ArraySize(ids);jt++){int oi=OperationIndex(request,labels[jt]);if(oi<0||g_opStatus[oi]!="APPLIED")applied=false;if(oi>=0&&g_opStatus[oi]=="UNKNOWN")unresolved=true;}if(applied){outcome="APPLIED";msg="Previously journaled operations reconciled as applied";}else if(unresolved){outcome="UNKNOWN";msg="Previously journaled operations remain unresolved; never reissued";}else{outcome="REJECTED";msg="Previously journaled operations were rejected or incomplete; never reissued";}return;}if(!FreshSafeCommand(obj,action,why)){msg=why;results=RejectedTicketResults(labels,why);return;}if(action=="CLOSE_ALL"&&!ExactPositionSet(ids,true)){msg="CLOSE_ALL tickets do not exactly match current position identifiers";results=RejectedTicketResults(labels,msg);return;}if(action=="CLOSE_POSITION_SELECTED"&&!ExactPositionSet(ids,false)){msg="Selected position identifiers are not all currently open in this account";results=RejectedTicketResults(labels,msg);return;}if((action=="CANCEL_PENDING_SELECTED"||action=="CANCEL_EA_PENDING")&&!ExactPendingSet(action,ids)){msg="Pending-order tickets do not exactly match current eligible pending orders";results=RejectedTicketResults(labels,msg);return;}
 datetime started=TimeGMT();bool created[];ArrayResize(created,ArraySize(ids));for(int t=0;t<ArraySize(ids);t++){int existing=OperationIndex(request,labels[t]);if(existing<0){existing=AddOperation(request,action,labels[t],started);created[t]=true;if(!PersistOperations()){g_opStatus[existing]="REJECTED";g_opMessage[existing]="Could not persist IN_PROGRESS operation; broker call withheld";g_opPhase[existing]="TERMINAL";PersistOperations();}}}
 bool persistOK=true;for(int t=0;t<ArraySize(ids);t++){int oi=OperationIndex(request,labels[t]);if(oi<0||g_opPhase[oi]=="TERMINAL")continue;if(g_opMessage[oi]=="Could not persist IN_PROGRESS operation; broker call withheld")continue;if(g_opPhase[oi]!="IN_PROGRESS")continue; // A restored IN_PROGRESS operation is reconciled, never submitted again.
 if(!created[t]){ReconcileOperation(oi);continue;}if(!PersistOperations()){g_opStatus[oi]="REJECTED";g_opPhase[oi]="TERMINAL";g_opMessage[oi]="Journal persistence failed; broker call withheld";persistOK=false;continue;}if(!FreshSafeCommand(obj,action,why)){g_opStatus[oi]="REJECTED";g_opPhase[oi]="TERMINAL";g_opMessage[oi]=why;PersistOperations();continue;}if(action=="CLOSE_ALL"&&!CurrentPositionsWithinSnapshot(ids)){g_opStatus[oi]="REJECTED";g_opPhase[oi]="TERMINAL";g_opMessage[oi]="A position outside the immutable CLOSE_ALL snapshot appeared before close call";PersistOperations();continue;}bool call=false;uint rc=0;string rcText="";if(StringFind(action,"CANCEL_")==0){if(!OrderSelect(ids[t])||!PendingType(OrderGetInteger(ORDER_TYPE))||(action=="CANCEL_EA_PENDING"&&OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic)){g_opStatus[oi]="REJECTED";g_opPhase[oi]="TERMINAL";g_opMessage[oi]="Ticket no longer identifies an eligible pending order";}else{call=trade.OrderDelete(ids[t]);rc=trade.ResultRetcode();rcText=trade.ResultRetcodeDescription();}}else{ulong actualTicket=0;if(!HasPositionIdentifier(ids[t],actualTicket)){ReconcileOperation(oi);if(g_opPhase[oi]!="TERMINAL"){g_opStatus[oi]="UNKNOWN";g_opMessage[oi]="Target identifier is absent; awaiting fresh authenticated heartbeat and exit-deal reconciliation";}}else{call=trade.PositionClose(actualTicket);rc=trade.ResultRetcode();rcText=trade.ResultRetcodeDescription();}}
 bool priceRetry=(rc==TRADE_RETCODE_REQUOTE||rc==TRADE_RETCODE_PRICE_CHANGED||rc==TRADE_RETCODE_PRICE_OFF);
 if((!call||(rc!=TRADE_RETCODE_DONE&&rc!=TRADE_RETCODE_PLACED&&rc!=TRADE_RETCODE_DONE_PARTIAL))&&priceRetry&&FreshSafeCommand(obj,action,why)){
   if(StringFind(action,"CANCEL_")==0){
     if(OrderSelect(ids[t])&&PendingType(OrderGetInteger(ORDER_TYPE))&&(action!="CANCEL_EA_PENDING"||OrderGetInteger(ORDER_MAGIC)==(long)InpMagic)){
       call=trade.OrderDelete(ids[t]);rc=trade.ResultRetcode();rcText=trade.ResultRetcodeDescription()+" (single safe retry)";
     }
   }else{
     ulong retryTicket=0;
     if(HasPositionIdentifier(ids[t],retryTicket)&&(action!="CLOSE_ALL"||CurrentPositionsWithinSnapshot(ids))){
       call=trade.PositionClose(retryTicket);rc=trade.ResultRetcode();rcText=trade.ResultRetcodeDescription()+" (single safe retry)";
     }
   }
 }
 if(g_opPhase[oi]!="TERMINAL"){if(!call||(rc!=TRADE_RETCODE_DONE&&rc!=TRADE_RETCODE_PLACED&&rc!=TRADE_RETCODE_DONE_PARTIAL)){g_opStatus[oi]="REJECTED";g_opPhase[oi]="TERMINAL";g_opMessage[oi]="Broker trade retcode "+(string)rc+": "+rcText;}else{g_opStatus[oi]="UNKNOWN";g_opPhase[oi]="AWAITING_RECONCILIATION";g_opMessage[oi]="Broker accepted request; awaiting fresh positions and authenticated history reconciliation";}}
 if(!PersistOperations()){g_opStatus[oi]="UNKNOWN";g_opPhase[oi]="AWAITING_RECONCILIATION";g_opMessage[oi]="Could not persist broker operation result; outcome remains unresolved";persistOK=false;g_state="STOPPED";g_lastError=g_opMessage[oi];}ReconcileOperation(oi);}
 results=OperationResults(request);bool allApplied=true,anyUnknown=false;for(int z=0;z<ArraySize(ids);z++){int oi=OperationIndex(request,labels[z]);if(oi<0||g_opStatus[oi]!="APPLIED")allApplied=false;if(oi>=0&&g_opStatus[oi]=="UNKNOWN")anyUnknown=true;}if(allApplied){outcome="APPLIED";msg="All ticket-scoped operations reconciled as applied";}else if(anyUnknown){outcome="UNKNOWN";msg="Some operations remain unresolved; they will be reconciled and never blindly reissued";}else{outcome="REJECTED";msg=persistOK?"One or more ticket-scoped operations were rejected":"Operation journal persistence failed; no unsafe retry was issued";}}
bool RefreshOperationAck(string request){string results=OperationResults(request);bool any=false,allApplied=true,unknown=false;for(int i=0;i<ArraySize(g_opRequest);i++)if(g_opRequest[i]==request){any=true;if(g_opStatus[i]!="APPLIED")allApplied=false;if(g_opStatus[i]=="UNKNOWN")unknown=true;}for(int i=0;i<ArraySize(g_processed);i++)if(g_processed[i]==request){g_ackResults[i]=results;if(any&&allApplied){g_ackOutcomes[i]="APPLIED";g_ackMessages[i]="All ticket-scoped operations reconciled as applied";}else if(unknown){g_ackOutcomes[i]="UNKNOWN";g_ackMessages[i]="Some operations remain unresolved; they will be reconciled and never blindly reissued";}else if(any){g_ackOutcomes[i]="REJECTED";g_ackMessages[i]="One or more ticket-scoped operations were rejected";}return PersistProcessed();}return false;}
void PublishReconciledOperationAcks(){for(int i=0;i<ArraySize(g_opRequest);i++){string request=g_opRequest[i];bool earlier=false;for(int j=0;j<i;j++)if(g_opRequest[j]==request)earlier=true;if(earlier)continue;int ai=-1;for(int k=0;k<ArraySize(g_processed);k++)if(g_processed[k]==request){ai=k;break;}if(ai<0)continue;string oldResults=g_ackResults[ai],oldOutcome=g_ackOutcomes[ai],newResults=OperationResults(request);bool any=false,allApplied=true,unknown=false;for(int k=0;k<ArraySize(g_opRequest);k++)if(g_opRequest[k]==request){any=true;if(g_opStatus[k]!="APPLIED")allApplied=false;if(g_opStatus[k]=="UNKNOWN")unknown=true;}string newOutcome=allApplied&&any?"APPLIED":(unknown?"UNKNOWN":"REJECTED"),newMessage=allApplied&&any?"All ticket-scoped operations reconciled as applied":(unknown?"Some operations remain unresolved; they will be reconciled and never blindly reissued":"One or more ticket-scoped operations were rejected");if(newResults==oldResults&&newOutcome==oldOutcome)continue;g_ackResults[ai]=newResults;g_ackOutcomes[ai]=newOutcome;g_ackMessages[ai]=newMessage;if(!PersistProcessed()){g_ackResults[ai]=oldResults;g_ackOutcomes[ai]=oldOutcome;continue;}Ack(request,newOutcome,newMessage,newResults);}}
void ReconcileOperations(){for(int i=0;i<ArraySize(g_opRequest);i++)if(g_opPhase[i]!="TERMINAL")ReconcileOperation(i);PublishReconciledOperationAcks();}


string StopCloseoutKey(){
   string server=AccountInfoString(ACCOUNT_SERVER);
   long hash=0;
   for(int i=0;i<StringLen(server);i++)hash=(hash*31+(long)StringGetCharacter(server,i))%2147483647;
   return StringFormat("DFXSTOP_%I64d_%I64d_%I64d",(long)AccountInfoInteger(ACCOUNT_LOGIN),(long)InpMagic,hash);
}
bool PersistStopCloseoutIntent(bool pending){
   g_stopCloseoutPending=pending;
   string key=StopCloseoutKey();
   if(pending){
      if(GlobalVariableSet(key,1.0)==0){g_stopCloseoutPending=true;return false;}
   }else if(GlobalVariableCheck(key)&&!GlobalVariableDel(key)){
      g_stopCloseoutPending=true;return false;
   }
   GlobalVariablesFlush();
   return true;
}
void CountBotExposure(int &positions,int &orders){
   positions=0;orders=0;
   for(int i=PositionsTotal()-1;i>=0;i--){
      ulong ticket=PositionGetTicket(i);
      if(ticket>0&&(ulong)PositionGetInteger(POSITION_MAGIC)==InpMagic)positions++;
   }
   for(int i=OrdersTotal()-1;i>=0;i--){
      ulong ticket=OrderGetTicket(i);
      if(ticket>0&&(ulong)OrderGetInteger(ORDER_MAGIC)==InpMagic&&PendingType(OrderGetInteger(ORDER_TYPE)))orders++;
   }
}
void AttemptBotStopCloseout(string &outcome,string &message){
   g_state="STOPPED";
   outcome="UNKNOWN";
   message="BOT STOPPED - Bot close-out remains pending";
   int remainingPositions=0,remainingOrders=0;
   CountBotExposure(remainingPositions,remainingOrders);
   if(remainingPositions==0&&remainingOrders==0){
      PersistStopCloseoutIntent(false);
      outcome="APPLIED";
      message="BOT STOPPED - All Bot trades closed";
      g_lastError="";
      g_lastReason=message;
      return;
   }
   if(!AccountIdentityMatches()||!TerminalInfoInteger(TERMINAL_CONNECTED)||
      !MQLInfoInteger(MQL_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){
      PersistStopCloseoutIntent(true);
      message="BOT STOPPED - MT5 account identity, connection or trade permission blocks close-out; retry remains armed";
      g_lastError=message;
      g_lastReason=message;
      return;
   }
   trade.SetExpertMagicNumber(InpMagic);
   trade.SetAsyncMode(false);
   // Cancel every Bot-owned pending order first. A late fill is caught by the
   // position pass and the persisted retry on the next timer cycle.
   for(int i=OrdersTotal()-1;i>=0;i--){
      ulong ticket=OrderGetTicket(i);
      if(ticket==0||(ulong)OrderGetInteger(ORDER_MAGIC)!=InpMagic||!PendingType(OrderGetInteger(ORDER_TYPE)))continue;
      bool submitted=trade.OrderDelete(ticket);
      uint retcode=trade.ResultRetcode();
      if((!submitted||retcode!=TRADE_RETCODE_DONE)&&OrderSelect(ticket))
         Print("STOP pending-order cancellation not yet confirmed: ",ticket," retcode=",retcode," ",trade.ResultRetcodeDescription());
   }
   // Close all Bot-owned positions. Partial fills and transient broker rejects
   // are not success: any residual exposure is retried on the next timer cycle.
   for(int i=PositionsTotal()-1;i>=0;i--){
      ulong ticket=PositionGetTicket(i);
      if(ticket==0||(ulong)PositionGetInteger(POSITION_MAGIC)!=InpMagic)continue;
      bool submitted=trade.PositionClose(ticket);
      uint retcode=trade.ResultRetcode();
      if((!submitted||(retcode!=TRADE_RETCODE_DONE&&retcode!=TRADE_RETCODE_DONE_PARTIAL))&&PositionSelectByTicket(ticket))
         Print("STOP position close not yet confirmed: ",ticket," retcode=",retcode," ",trade.ResultRetcodeDescription());
   }
   CountBotExposure(remainingPositions,remainingOrders);
   if(remainingPositions==0&&remainingOrders==0){
      PersistStopCloseoutIntent(false);
      outcome="APPLIED";
      message="BOT STOPPED - All Bot trades closed";
      g_lastError="";
      g_lastReason=message;
   }else{
      PersistStopCloseoutIntent(true);
      outcome="UNKNOWN";
      message=StringFormat("BOT STOPPED - %d Bot position(s) and %d Bot pending order(s) remain; automatic close-out retry is armed",
                           remainingPositions,remainingOrders);
      g_lastError=message;
      g_lastReason=message;
   }
}
void RetryPendingStopCloseout(){
   if(!g_stopCloseoutPending)return;
   datetime now=TimeGMT();
   if(g_lastStopCloseoutAttemptUtc>0&&now-g_lastStopCloseoutAttemptUtc<MathMax(1,InpPollSeconds))return;
   g_lastStopCloseoutAttemptUtc=now;
   string outcome,message;
   AttemptBotStopCloseout(outcome,message);
}
void StopAndCloseBotTrades(string &outcome,string &message){
   g_state="STOPPED";
   PersistStopCloseoutIntent(true);
   g_lastStopCloseoutAttemptUtc=0;
   RetryPendingStopCloseout();
   if(g_stopCloseoutPending){
      outcome="UNKNOWN";
      message=g_lastError;
      if(message=="")message="BOT STOPPED - close-out not yet confirmed; automatic retry is armed";
   }else{
      outcome="APPLIED";
      message="BOT STOPPED - All Bot trades closed";
   }
}

void ProcessCommands(){if(g_fileBridge){PollFileCommand();return;}if(g_terminalToken=="")return;string r=Api("GET","/v1/terminal/commands?cursor="+IntegerToString(g_cursor));if(r=="")return;int c=(int)JNum(r,"cursor",g_cursor); // parse documented command objects with bounded extraction
 int pos=StringFind(r,"\"commands\"");if(pos>=0){pos=StringFind(r,"{",pos);while(pos>=0){string obj=ObjectAt(r,pos);if(obj=="")break;int end=pos+StringLen(obj)-1;string id=JStr(obj,"id"),action=JStr(obj,"action");if(id=="")break;bool done=false;for(int i=0;i<ArraySize(g_processed);i++)if(g_processed[i]==id)done=true;if(done){for(int ai=0;ai<ArraySize(g_processed);ai++)if(g_processed[ai]==id){if(g_ackOutcomes[ai]=="IN_PROGRESS"){g_ackOutcomes[ai]="UNKNOWN";g_ackMessages[ai]="Interrupted after durable command intent; command was not re-applied; outcome requires reconciliation";if(!PersistProcessed()){g_state="STOPPED";g_lastError="Could not persist unresolved command outcome; acknowledgement withheld";return;}}if(action=="CANCEL_PENDING_SELECTED"||action=="CANCEL_EA_PENDING"||action=="CLOSE_POSITION_SELECTED"||action=="CLOSE_ALL"){if(!RefreshOperationAck(id)){g_state="STOPPED";g_lastError="Reconciled operation acknowledgement was not durably saved; acknowledgement withheld";return;}}Ack(id,g_ackOutcomes[ai],g_ackMessages[ai]);}}else{int intent=ArraySize(g_processed);ArrayResize(g_processed,intent+1);ArrayResize(g_ackOutcomes,intent+1);ArrayResize(g_ackMessages,intent+1);ArrayResize(g_ackResults,intent+1);g_processed[intent]=id;g_ackOutcomes[intent]="IN_PROGRESS";g_ackMessages[intent]="Durable command intent; awaiting outcome";g_ackResults[intent]="[]";if(!PersistProcessed()){ArrayResize(g_processed,intent);ArrayResize(g_ackOutcomes,intent);ArrayResize(g_ackMessages,intent);ArrayResize(g_ackResults,intent);g_state="STOPPED";g_lastError="Command intent journal could not be verified; command withheld";return;}string outcome="APPLIED",msg="Command applied",results="[]";if(action=="CANCEL_PENDING_SELECTED"||action=="CANCEL_EA_PENDING"||action=="CLOSE_POSITION_SELECTED"||action=="CLOSE_ALL"){ExecuteTicketOperation(id,action,obj,outcome,msg,results);}else if(action=="PLACE_MARKET_ORDER"){if(!g_startupRecoveryReady){outcome="REJECTED";msg="Startup broker snapshot and persisted journals are not reconciled; phone market order withheld";}else{string orderConfig=ConfigObject(obj),orderRequest=JStr(obj,"request_id");ExecutePhoneMarketOrder(orderConfig,orderRequest,outcome,msg);}}else if(action=="SET_ANALYZER_CHART"){string chartConfig=ConfigObject(obj),chartSymbol=JStr(chartConfig,"symbol",""),chartTf=JStr(chartConfig,"timeframe","M15");ENUM_TIMEFRAMES chartPeriod=ParseTF(chartTf);MqlTick chartTick;if(chartSymbol==""||StringLen(chartSymbol)>64||chartPeriod==PERIOD_CURRENT||!SymbolSelect(chartSymbol,true)||!SymbolInfoTick(chartSymbol,chartTick)||!QuoteFresh(chartSymbol,chartTick)){outcome="REJECTED";msg="Analyzer selection requires an exact Market Watch symbol, supported timeframe and fresh MT5 quote";}else{g_analyzerSymbol=chartSymbol;g_analyzerTimeframe=chartTf;msg="Analyzer market selection updated";}}else if(action=="TIGHTEN_POSITION_SL"){if(!g_startupRecoveryReady){outcome="REJECTED";msg="Startup broker snapshot and persisted journals are not reconciled; position stop change withheld";}else{string stopConfig=ConfigObject(obj),stopRequest=JStr(obj,"request_id");ExecutePhonePositionStopTighten(stopConfig,stopRequest,id,outcome,msg);}}else if(action=="START"){if(!g_startupRecoveryReady){g_state="STOPPED";outcome="REJECTED";msg="Startup broker snapshot and persisted journals are not reconciled; START withheld";}else{string cfgobj=ConfigObject(obj),why;string syms[],tfs[];double risk,daily;int concurrent;if(!ValidConfig(cfgobj,syms,tfs,risk,daily,concurrent,why)){g_state="STOPPED";outcome="REJECTED";msg=why;}else if(!ExpandMarketWatchSymbols(syms,why)){g_state="STOPPED";outcome="REJECTED";msg=why;}else if((g_expectedAccountMode=="LIVE"&&!g_scanOnly&&!MainExecutionLeaseReady())||!AccountIdentityMatches()||!TerminalInfoInteger(TERMINAL_CONNECTED)||(!g_scanOnly&&(!MQLInfoInteger(MQL_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)))){g_state="STOPPED";outcome="REJECTED";msg="Main Bridge lease, terminal connectivity, identity or trade permission check failed";}else if(!g_scanOnly&&(AccountInfoDouble(ACCOUNT_BALANCE)<=0||AccountInfoDouble(ACCOUNT_EQUITY)<=0)){g_state="STOPPED";outcome="REJECTED";msg="Invalid account snapshot";}else{bool ready=true;for(int si=0;si<ArraySize(syms);si++){if(!SymbolSelect(syms[si],true))ready=false;for(int ti=0;ti<ArraySize(tfs);ti++){ENUM_TIMEFRAMES mtf=ParseTF(tfs[ti]);MqlRates hr[];ArraySetAsSeries(hr,true);MqlTick tq;if(mtf==PERIOD_CURRENT||!MarketReady(syms[si],mtf)||CopyRates(syms[si],mtf,0,80,hr)<50||!SymbolInfoTick(syms[si],tq)||tq.bid<=0||tq.ask<=tq.bid||!QuoteFresh(syms[si],tq))ready=false;}}if(!g_scanOnly&&!ready){g_state="STOPPED";outcome="REJECTED";msg="Requested symbols/timeframes lack fresh quotes or sufficient history";}else{g_dailyLossPercent=daily;if(!g_scanOnly&&!RiskDayOK()){g_state="STOPPED";outcome="REJECTED";msg="DAILY RISK GUARD: START blocked by breached daily limit or unavailable broker P&L history";}else{ArrayCopy(g_symbols,syms);ArrayCopy(g_tfs,tfs);g_riskPercent=risk;g_maxConcurrent=concurrent;g_state="RUNNING";msg="Started with validated runtime configuration";}}}}}else if(action=="STOP"||action=="EMERGENCY_STOP"){StopAndCloseBotTrades(outcome,msg);}else if(action=="PAUSE"){g_state="PAUSED";msg="Paused; open positions untouched";}else if(action=="RESUME"){if(!g_startupRecoveryReady){g_state="STOPPED";outcome="REJECTED";msg="Startup broker snapshot and persisted journals are not reconciled; RESUME withheld";}else if((g_scanOnly||((g_expectedAccountMode!="LIVE"||MainExecutionLeaseReady())&&RiskDayOK()&&MQLInfoInteger(MQL_TRADE_ALLOWED)&&AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)&&AccountInfoInteger(ACCOUNT_TRADE_EXPERT)))&&AccountIdentityMatches()&&TerminalInfoInteger(TERMINAL_CONNECTED)){g_state="RUNNING";msg="Resumed after Main lease, daily risk and terminal checks";}else{g_state="STOPPED";outcome="REJECTED";msg="Daily risk guard or terminal checks failed; inspect account P&L and lockout";}}else{outcome="REJECTED";msg="Unknown action";}g_ackOutcomes[intent]=outcome;g_ackMessages[intent]=msg;g_ackResults[intent]=results;if(!PersistProcessed()){g_ackOutcomes[intent]="IN_PROGRESS";g_ackMessages[intent]="Outcome persistence failed; acknowledgement withheld";g_state="STOPPED";g_lastError="Command outcome journal could not be verified; acknowledgement withheld and command will not be re-applied in this session";return;}Ack(id,outcome,msg,results);}pos=StringFind(r,"{",end+1);if(pos<0)break;}}
 if(c>g_cursor){int previousCursor=g_cursor;g_cursor=c;if(!SaveCursor()){g_cursor=previousCursor;g_state="STOPPED";g_lastError="Command cursor persistence failed; cursor retained and new entries stopped";}}}
void ReconcileOrder(){if(g_sigOrder==""||g_sigRequestedVolume<=0)return;ulong order=(ulong)StringToInteger(g_sigOrder),position=0;double executed=0,weightedEntry=0;datetime openedAt=0;bool closed=false;if(HistorySelect(TimeCurrent()-86400*30,TimeCurrent())){for(int i=HistoryDealsTotal()-1;i>=0;i--){ulong d=HistoryDealGetTicket(i);if(!d||(ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic||HistoryDealGetString(d,DEAL_SYMBOL)!=g_sigSymbol)continue;ulong dealOrder=(ulong)HistoryDealGetInteger(d,DEAL_ORDER);ulong dealPosition=(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID);if(dealOrder!=order&&!(g_sigPosition!=""&&dealPosition==(ulong)StringToInteger(g_sigPosition)))continue;long entry=HistoryDealGetInteger(d,DEAL_ENTRY);if(entry==DEAL_ENTRY_IN){double dv=HistoryDealGetDouble(d,DEAL_VOLUME),dp=HistoryDealGetDouble(d,DEAL_PRICE);if(!Finite(dv)||dv<=0||!Finite(dp)||dp<=0)continue;executed+=dv;weightedEntry+=dp*dv;if(position==0)position=dealPosition;datetime dt=(datetime)HistoryDealGetInteger(d,DEAL_TIME);if(openedAt==0||dt<openedAt)openedAt=dt;}else if(entry==DEAL_ENTRY_INOUT){closed=true;}if(entry==DEAL_ENTRY_OUT||entry==DEAL_ENTRY_OUT_BY)closed=true;}}g_sigExecutedVolume=executed;if(executed>0){g_sigActualEntry=weightedEntry/executed;g_sigOpenedAt=openedAt;}if(position>0)g_sigPosition=(string)position;if(executed>0&&executed+0.0000001<g_sigRequestedVolume){g_sigExecutionState="PARTIALLY_FILLED";g_sigRationale="Cumulative broker deals reconciled; partial fill";}else if(executed+0.0000001>=g_sigRequestedVolume){bool positionFound=false;for(int i=PositionsTotal()-1;i>=0;i--){ulong ticket=PositionGetTicket(i);if(ticket>0&&(ulong)PositionGetInteger(POSITION_IDENTIFIER)==position&&(ulong)PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic){positionFound=true;double actualSl=PositionGetDouble(POSITION_SL),actualTp=PositionGetDouble(POSITION_TP);if((g_sigSL>0&&MathAbs(actualSl-g_sigSL)>SymbolInfoDouble(g_sigSymbol,SYMBOL_POINT)*2)||(g_sigTP>0&&MathAbs(actualTp-g_sigTP)>SymbolInfoDouble(g_sigSymbol,SYMBOL_POINT)*2)){g_sigExecutionState="POSITION_RECONCILED_SLTP_UNVERIFIED";g_sigRationale="Fill reconciled but broker SL/TP differs from requested protection";}else{g_sigExecutionState="POSITION_RECONCILED_SLTP_VERIFIED";g_sigRationale="Fill and broker position protection reconciled";}break;}}if(!positionFound)g_sigExecutionState=closed?"CLOSED_DEAL_RECONCILED":"FILLED_POSITION_NOT_FOUND";}else if(HistoryOrderSelect(order)){ENUM_ORDER_STATE os=(ENUM_ORDER_STATE)HistoryOrderGetInteger(order,ORDER_STATE);if(os==ORDER_STATE_CANCELED||os==ORDER_STATE_EXPIRED)g_sigExecutionState="CANCELLED_OR_EXPIRED";else if(os==ORDER_STATE_REJECTED)g_sigExecutionState="REJECTED";else if(os==ORDER_STATE_PLACED||os==ORDER_STATE_PARTIAL)g_sigExecutionState="ORDER_SUBMITTED";else g_sigExecutionState="UNKNOWN_REQUIRES_RECONCILIATION";}else g_sigExecutionState="UNKNOWN_REQUIRES_RECONCILIATION";}
void CancelNewsBlockedPendingOrders(){for(int i=OrdersTotal()-1;i>=0;i--){ulong ticket=OrderGetTicket(i);if(!ticket||OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic)continue;string sym=OrderGetString(ORDER_SYMBOL);if(NewsClear(sym)){continue;}long typ=OrderGetInteger(ORDER_TYPE);if(typ!=ORDER_TYPE_BUY_LIMIT&&typ!=ORDER_TYPE_SELL_LIMIT&&typ!=ORDER_TYPE_BUY_STOP&&typ!=ORDER_TYPE_SELL_STOP&&typ!=ORDER_TYPE_BUY_STOP_LIMIT&&typ!=ORDER_TYPE_SELL_STOP_LIMIT)continue;if(trade.OrderDelete(ticket)){if(HistoryOrderSelect(ticket)){ENUM_ORDER_STATE state=(ENUM_ORDER_STATE)HistoryOrderGetInteger(ticket,ORDER_STATE);if(state!=ORDER_STATE_CANCELED&&state!=ORDER_STATE_EXPIRED)g_lastError="News blackout cancellation was not confirmed in broker history";}}else g_lastError="News blackout pending-order cancellation request failed";}}
void OnTradeTransaction(const MqlTradeTransaction &trans,const MqlTradeRequest &request,const MqlTradeResult &result){if(g_fileBridge)WriteClaimFile();if(trans.order>0&&(g_sigOrder==""||(ulong)StringToInteger(g_sigOrder)==trans.order)){if(g_sigOrder=="")g_sigOrder=(string)trans.order;ReconcileOrder();if(!PersistOrderState()){g_sigExecutionState="SUBMISSION_UNKNOWN";g_sigRationale="Trade event received but journal write failed; outcome UNKNOWN";g_state="STOPPED";g_lastError=g_sigRationale;}}}
 string StateJson(){string state=g_state;if(g_state=="RUNNING"&&(!AccountIdentityMatches()||!TerminalInfoInteger(TERMINAL_CONNECTED)||(!g_scanOnly&&(!MQLInfoInteger(MQL_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)))))state="ERROR";return state;}
string PositionsJson(){string a="[";bool first=true;for(int i=PositionsTotal()-1;i>=0;i--){ulong ticket=PositionGetTicket(i);if(!ticket)continue;if(!first)a+=",";first=false;ulong pid=(ulong)PositionGetInteger(POSITION_IDENTIFIER);bool managed=(ulong)PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic;a+=StringFormat("{\"ticket\":\"%I64u\",\"position_id\":\"%I64u\",\"managed_by_ea\":%s,\"magic\":%I64u,\"symbol\":\"%s\",\"direction\":\"%s\",\"volume\":%.4f,\"open_price\":%.10f,\"stop_loss\":%.10f,\"take_profit\":%.10f,\"floating_profit\":%.2f,\"commission\":null,\"swap\":%.2f,\"fees\":null}",ticket,pid,managed?"true":"false",(ulong)PositionGetInteger(POSITION_MAGIC),Esc(PositionGetString(POSITION_SYMBOL)),PositionGetInteger(POSITION_TYPE)==POSITION_TYPE_BUY?"BUY":"SELL",PositionGetDouble(POSITION_VOLUME),PositionGetDouble(POSITION_PRICE_OPEN),PositionGetDouble(POSITION_SL),PositionGetDouble(POSITION_TP),PositionGetDouble(POSITION_PROFIT),PositionGetDouble(POSITION_SWAP));}return a+"]";}
string OrdersJson(){string a="[";bool first=true;for(int i=OrdersTotal()-1;i>=0;i--){ulong ticket=OrderGetTicket(i);if(!ticket)continue;if(!first)a+=",";first=false;long typ=OrderGetInteger(ORDER_TYPE);bool managed=OrderGetInteger(ORDER_MAGIC)==(long)InpMagic;string dir=(typ==ORDER_TYPE_SELL||typ==ORDER_TYPE_SELL_LIMIT||typ==ORDER_TYPE_SELL_STOP||typ==ORDER_TYPE_SELL_STOP_LIMIT)?"SELL":"BUY";a+=StringFormat("{\"ticket\":\"%I64u\",\"position_id\":\"%I64d\",\"managed_by_ea\":%s,\"symbol\":\"%s\",\"direction\":\"%s\",\"state\":\"PENDING\",\"volume\":%.4f,\"remaining_volume\":%.4f,\"open_price\":%.10f,\"stop_loss\":%.10f,\"take_profit\":%.10f}",ticket,OrderGetInteger(ORDER_POSITION_ID),managed?"true":"false",Esc(OrderGetString(ORDER_SYMBOL)),dir,OrderGetDouble(ORDER_VOLUME_INITIAL),OrderGetDouble(ORDER_VOLUME_CURRENT),OrderGetDouble(ORDER_PRICE_OPEN),OrderGetDouble(ORDER_SL),OrderGetDouble(ORDER_TP));}return a+"]";}
string DealsJson()
{
   string output="[";
   bool first=true;
   datetime from=TimeCurrent()-86400*90;
   if(HistorySelect(from,TimeCurrent()))
   {
      int total=HistoryDealsTotal(),emitted=0;
      for(int i=total-1;i>=0&&emitted<100;i--)
      {
         ulong d=HistoryDealGetTicket(i);
         if(!d||(ulong)HistoryDealGetInteger(d,DEAL_MAGIC)!=(ulong)InpMagic)continue;
         long entry=HistoryDealGetInteger(d,DEAL_ENTRY);
         if(entry!=DEAL_ENTRY_OUT&&entry!=DEAL_ENTRY_OUT_BY&&entry!=DEAL_ENTRY_INOUT)continue;
         ulong pid=(ulong)HistoryDealGetInteger(d,DEAL_POSITION_ID);
         string sym=HistoryDealGetString(d,DEAL_SYMBOL),openDirection="UNAVAILABLE";
         double entryVolume=0,entryWeightedPrice=0,entryCommission=0,entryFees=0,entrySwap=0,positionExitVolume=0,openVolume=0;
         datetime opened=0;
         bool entryDataValid=true;
         for(int j=0;j<total;j++)
         {
            ulong e=HistoryDealGetTicket(j);
            if(!e||(ulong)HistoryDealGetInteger(e,DEAL_POSITION_ID)!=pid||(ulong)HistoryDealGetInteger(e,DEAL_MAGIC)!=(ulong)InpMagic||HistoryDealGetString(e,DEAL_SYMBOL)!=sym)continue;
            long et=HistoryDealGetInteger(e,DEAL_ENTRY);
            double ev=HistoryDealGetDouble(e,DEAL_VOLUME),ep=HistoryDealGetDouble(e,DEAL_PRICE);
            double ec=HistoryDealGetDouble(e,DEAL_COMMISSION),ef=HistoryDealGetDouble(e,DEAL_FEE),esw=HistoryDealGetDouble(e,DEAL_SWAP);
            if(!Finite(ev)||ev<=0||!Finite(ec)||!Finite(ef)||!Finite(esw)){entryDataValid=false;continue;}
            if(et==DEAL_ENTRY_IN)
            {
               if(!Finite(ep)||ep<=0){entryDataValid=false;continue;}
               entryVolume+=ev;entryWeightedPrice+=ev*ep;entryCommission+=ec;entryFees+=ef;entrySwap+=esw;
               datetime dt=(datetime)HistoryDealGetInteger(e,DEAL_TIME);
               if(opened==0||dt<opened){opened=dt;openDirection=HistoryDealGetInteger(e,DEAL_TYPE)==DEAL_TYPE_BUY?"BUY":"SELL";}
            }
            else if(et==DEAL_ENTRY_OUT||et==DEAL_ENTRY_OUT_BY)positionExitVolume+=ev;
            else if(et==DEAL_ENTRY_INOUT)entryDataValid=false;
         }
         bool stillOpen=false;
         for(int k=PositionsTotal()-1;k>=0;k--)
         {
            ulong positionTicket=PositionGetTicket(k);
            if(positionTicket>0&&(ulong)PositionGetInteger(POSITION_IDENTIFIER)==pid&&(ulong)PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic){stillOpen=true;openVolume=PositionGetDouble(POSITION_VOLUME);break;}
         }
         double tolerance=MathMax(0.0000001,entryVolume*0.00001);
         bool costsAvailable=entryDataValid&&entryVolume>0&&(stillOpen?MathAbs(entryVolume-positionExitVolume-openVolume)<=tolerance:MathAbs(positionExitVolume-entryVolume)<=tolerance);
         double entryPrice=entryVolume>0?entryWeightedPrice/entryVolume:0;
         string openedAt=entryVolume>0?BrokerTime(opened):"UNAVAILABLE";
         double closeVolume=HistoryDealGetDouble(d,DEAL_VOLUME),closeCommission=HistoryDealGetDouble(d,DEAL_COMMISSION),closeFee=HistoryDealGetDouble(d,DEAL_FEE),closeSwap=HistoryDealGetDouble(d,DEAL_SWAP);
         string costFields;
         if(costsAvailable&&Finite(closeVolume)&&closeVolume>0)
         {
            double share=closeVolume/entryVolume;
            costFields=StringFormat("\"commission\":%.2f,\"swap\":%.2f,\"fees\":%.2f",closeCommission+entryCommission*share,closeSwap+entrySwap*share,closeFee+entryFees*share);
         }
         else costFields=StringFormat("\"commission\":null,\"swap\":%.2f,\"fees\":null",closeSwap);
         if(!first)output+=",";
         first=false;emitted++;
         output+=StringFormat("{\"ticket\":\"%I64u\",\"position_id\":\"%I64u\",\"managed_by_ea\":true,\"magic\":%I64u,\"symbol\":\"%s\",\"direction\":\"%s\",\"entry_price\":%.10f,\"opened_at\":\"%s\",\"closed_at\":\"%s\",\"volume\":%.4f,\"price\":%.10f,\"profit\":%.2f,\"comment\":\"%s\",%s}",
                              d,pid,(ulong)InpMagic,Esc(sym),openDirection,entryPrice,openedAt,BrokerTime((datetime)HistoryDealGetInteger(d,DEAL_TIME)),closeVolume,HistoryDealGetDouble(d,DEAL_PRICE),HistoryDealGetDouble(d,DEAL_PROFIT),Esc(HistoryDealGetString(d,DEAL_COMMENT)),costFields);
      }
   }
   return output+"]";
}
string LastSignalJson(){if(g_sigSymbol=="")return "null";return StringFormat("{\"state\":\"%s\",\"signal_key\":\"%s\",\"strategy\":\"%s\",\"execution_state\":\"%s\",\"symbol\":\"%s\",\"timeframe\":\"%s\",\"direction\":\"%s\",\"entry\":%.10f,\"actual_entry\":%.10f,\"submitted_at\":\"%s\",\"opened_at\":\"%s\",\"stop_loss\":%.10f,\"take_profit\":%.10f,\"risk_percent\":%.4f,\"requested_volume\":%.4f,\"executed_volume\":%.4f,\"rationale\":\"%s\",\"reason\":\"%s\",\"confidence\":%.2f,\"confidence_percent\":%.2f,\"order_retcode\":\"%s\",\"order\":\"%s\",\"deal\":\"%s\",\"position\":\"%s\",\"cost_model\":\"%s\",\"news_status\":\"%s\",\"news_detail\":\"%s\",\"news_source\":\"%s\",\"news_event\":\"%s\",\"news_currency\":\"%s\",\"news_retrieved_at_ms\":%I64d}",g_sigState,Esc(g_lastSignal),Esc(g_strategy),g_sigExecutionState,Esc(g_sigSymbol),Esc(g_sigTf),Esc(g_sigDirection),g_sigEntry,g_sigActualEntry,(g_sigSubmittedAt>0?IsoUtc(g_sigSubmittedAt):"UNAVAILABLE"),(g_sigOpenedAt>0?BrokerTime(g_sigOpenedAt):"UNAVAILABLE"),g_sigSL,g_sigTP,g_sigRisk,g_sigRequestedVolume,g_sigExecutedVolume,Esc(g_sigRationale),Esc(g_sigRationale),g_sigConfidence,g_sigConfidence,Esc(g_sigRetcode),Esc(g_sigOrder),Esc(g_sigDeal),Esc(g_sigPosition),Esc(InpCostModel),Esc(g_newsStatus),Esc(g_newsDetail),Esc(g_newsSource),Esc(g_newsEvent),Esc(g_newsCurrency),g_newsRetrievedMs);}
string NewsJson(){return StringFormat("{\"status\":\"%s\",\"detail\":\"%s\",\"source\":\"%s\",\"event\":\"%s\",\"currency\":\"%s\",\"retrieved_at_ms\":%I64d,\"coverage_from_ms\":%I64d,\"coverage_to_ms\":%I64d,\"event_time_ms\":%I64d,\"blackout_start_ms\":%I64d,\"blackout_end_ms\":%I64d}",Esc(g_newsStatus),Esc(g_newsDetail),Esc(g_newsSource),Esc(g_newsEvent),Esc(g_newsCurrency),g_newsRetrievedMs,g_newsCoverageFromMs,g_newsCoverageToMs,g_newsEventMs,g_newsBlackoutStartMs,g_newsBlackoutEndMs);}
string ActiveChartSymbol(){
   if(g_analyzerSymbol!="")return g_analyzerSymbol;
   string selected=Trim(ChartSymbol(0));
   if(selected=="")selected=(ArraySize(g_symbols)>0?Trim(g_symbols[0]):"");
   return selected;
}
string ActiveChartTimeframeLabel(){
   if(g_analyzerTimeframe!="")return g_analyzerTimeframe;
   ENUM_TIMEFRAMES tf=(ENUM_TIMEFRAMES)ChartPeriod(0);
   switch(tf){
      case PERIOD_M1:return "M1";
      case PERIOD_M5:return "M5";
      case PERIOD_M15:return "M15";
      case PERIOD_M30:return "M30";
      case PERIOD_H1:return "H1";
      case PERIOD_H4:return "H4";
      case PERIOD_D1:return "D1";
      case PERIOD_W1:return "W1";
   }
   return "M15";
}
string BrokerQuotesJson(){
   string output="[";
   int emitted=0;
   string quoteSymbols[128];
   int quoteSymbolCount=0;
   string chartSymbol=ActiveChartSymbol();
   if(chartSymbol!=""){
      quoteSymbols[quoteSymbolCount]=chartSymbol;
      quoteSymbolCount++;
   }
   int marketWatchCount=SymbolsTotal(true);
   for(int i=0;i<marketWatchCount&&quoteSymbolCount<ArraySize(quoteSymbols);i++){
      string configured=Trim(SymbolName(i,true));
      if(configured=="")continue;
      bool duplicate=false;
      for(int j=0;j<quoteSymbolCount;j++)if(StringCompare(quoteSymbols[j],configured,false)==0){duplicate=true;break;}
      if(!duplicate){quoteSymbols[quoteSymbolCount]=configured;quoteSymbolCount++;}
   }
   datetime utcNow=TimeGMT();
   datetime serverNow=TimeTradeServer();
   long serverUtcOffsetMs=(long)(serverNow-utcNow)*1000;
   long nowMs=(long)utcNow*1000;
   for(int i=0;i<quoteSymbolCount&&emitted<32;i++){
      string sym=quoteSymbols[i];
      MqlTick q;
      if(!SymbolInfoTick(sym,q))continue;
      long stamp=(long)q.time_msc-serverUtcOffsetMs;
      long ageMs=nowMs-stamp;
      long allowedAgeMs=(long)QuoteFreshnessSeconds(sym)*1000;
      int digits=(int)SymbolInfoInteger(sym,SYMBOL_DIGITS);
      if(stamp<=0||ageMs < -3000||ageMs > allowedAgeMs||digits<0||digits>12||
         !Finite(q.bid)||!Finite(q.ask)||q.bid<=0||q.ask<q.bid)continue;
      if(emitted>0)output+=",";
      double gateMargin=0;
      bool gateMarginOk=OrderCalcMargin(ORDER_TYPE_BUY,sym,
         SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN),q.ask,gateMargin)&&Finite(gateMargin)&&gateMargin>0;
      double marginPerLot=gateMarginOk&&SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN)>0
         ?gateMargin/SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN):0;
      output+=StringFormat("{\"symbol\":\"%s\",\"bid\":%.10f,\"ask\":%.10f,\"digits\":%d,\"timestamp_ms\":%I64d,\"tick_value\":%.8f,\"tick_size\":%.10f,\"contract_size\":%.4f,\"min_lot\":%.4f,\"max_lot\":%.4f,\"lot_step\":%.4f,\"stop_level_pts\":%I64d,\"freeze_level_pts\":%I64d,\"margin_per_lot\":%.4f}",
                           Esc(sym),q.bid,q.ask,digits,stamp,
                           SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_VALUE),
                           SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_SIZE),
                           SymbolInfoDouble(sym,SYMBOL_TRADE_CONTRACT_SIZE),
                           SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN),
                           SymbolInfoDouble(sym,SYMBOL_VOLUME_MAX),
                           SymbolInfoDouble(sym,SYMBOL_VOLUME_STEP),
                           SymbolInfoInteger(sym,SYMBOL_TRADE_STOPS_LEVEL),
                           SymbolInfoInteger(sym,SYMBOL_TRADE_FREEZE_LEVEL),
                           marginPerLot);
      emitted++;
   }
   return output+"]";
}
ENUM_TIMEFRAMES AnalyzerChartTimeframe(int index){
   switch(index){
      case 0:return PERIOD_M1;
      case 1:return PERIOD_M5;
      case 2:return PERIOD_M15;
      case 3:return PERIOD_M30;
      case 4:return PERIOD_H1;
      case 5:return PERIOD_H4;
      case 6:return PERIOD_D1;
      case 7:return PERIOD_W1;
   }
   return PERIOD_CURRENT;
}
string AnalyzerChartTimeframeLabel(int index){
   switch(index){
      case 0:return "M1";
      case 1:return "M5";
      case 2:return "M15";
      case 3:return "M30";
      case 4:return "H1";
      case 5:return "H4";
      case 6:return "D1";
      case 7:return "W1";
   }
   return "";
}
string BrokerCandlesJson(){
   string output="[";
   int emitted=0;
   datetime utcNow=TimeGMT();
   datetime serverNow=TimeTradeServer();
   long serverUtcOffsetSeconds=(long)(serverNow-utcNow);
   long nowMs=(long)utcNow*1000;
   string chartSymbols[32];
   int symbolCount=0;
   string activeSymbol=ActiveChartSymbol();
   string wants[6]={"EURUSD","GBPUSD","XAUUSD","EUR/USD","GBP/USD","XAU/USD"};
   if(activeSymbol!=""){
      chartSymbols[symbolCount]=activeSymbol;
      symbolCount++;
   }
   for(int wi=0;wi<ArraySize(wants);wi++){
      string bare=wants[wi];
      StringReplace(bare,"/","");
      string resolved="",rwhy="";
      if(!ResolveTerminalSymbol(bare,resolved,rwhy))resolved="";
      if(resolved!=""){
         bool dup=false;
         for(int di=0;di<symbolCount;di++) if(chartSymbols[di]==resolved) dup=true;
         if(!dup&&symbolCount<ArraySize(chartSymbols)){chartSymbols[symbolCount]=resolved;symbolCount++;}
      }
   }
   if(ArraySize(g_symbols)>0){
      for(int gi=0;gi<ArraySize(g_symbols)&&symbolCount<ArraySize(chartSymbols);gi++){
         string configured=Trim(g_symbols[gi]);
         if(configured=="")continue;
         bool dup=false;
         for(int di=0;di<symbolCount;di++) if(chartSymbols[di]==configured) dup=true;
         if(!dup){chartSymbols[symbolCount]=configured;symbolCount++;}
      }
   }
   for(int si=0;si<symbolCount&&si<16&&emitted<8000;si++){
      string sym=chartSymbols[si];
      for(int ti=0;ti<8;ti++){
         ENUM_TIMEFRAMES tf=AnalyzerChartTimeframe(ti);
         string label=AnalyzerChartTimeframeLabel(ti);
         if(tf==PERIOD_CURRENT||label=="")continue;
         MqlRates rates[];
         ArraySetAsSeries(rates,true);
         int got=CopyRates(sym,tf,1,80,rates);
         if(got<1)continue;
         for(int ri=got-1;ri>=0&&emitted<8000;ri--){
            MqlRates bar=rates[ri];
            double o=bar.open,h=bar.high,l=bar.low,c=bar.close,v=(double)bar.tick_volume;
            long stamp=((long)bar.time-serverUtcOffsetSeconds)*1000;
            if(stamp<=0||stamp>nowMs||!Finite(o)||!Finite(h)||!Finite(l)||!Finite(c)||
               o<=0||h<MathMax(o,c)||l>MathMin(o,c)||h<l||!Finite(v)||v<0)continue;
            if(emitted>0)output+=",";
            output+=StringFormat("{\"symbol\":\"%s\",\"timeframe\":\"%s\",\"timestamp_ms\":%I64d,\"open\":%.10f,\"high\":%.10f,\"low\":%.10f,\"close\":%.10f,\"volume\":%.0f,\"complete\":true}",
                                 Esc(sym),label,stamp,o,h,l,c,v);
            emitted++;
         }
      }
   }
   return output+"]";
}

bool BotProfitToday(double &netProfit){
   netProfit=0.0;
   MqlDateTime dayParts;
   TimeToStruct(TimeCurrent(),dayParts);
   dayParts.hour=0;dayParts.min=0;dayParts.sec=0;
   datetime dayStart=StructToTime(dayParts);
   if(!HistorySelect(dayStart,TimeCurrent()))return false;
   for(int i=0;i<HistoryDealsTotal();i++){
      ulong deal=HistoryDealGetTicket(i);
      if(deal==0||(ulong)HistoryDealGetInteger(deal,DEAL_MAGIC)!=InpMagic)continue;
      double profit=HistoryDealGetDouble(deal,DEAL_PROFIT);
      double commission=HistoryDealGetDouble(deal,DEAL_COMMISSION);
      double swap=HistoryDealGetDouble(deal,DEAL_SWAP);
      double fee=HistoryDealGetDouble(deal,DEAL_FEE);
      if(!Finite(profit)||!Finite(commission)||!Finite(swap)||!Finite(fee))return false;
      netProfit+=profit+commission+swap+fee;
   }
   return Finite(netProfit);
}

string EaClaimAbsolutePath(){
   string data=TerminalInfoString(TERMINAL_DATA_PATH);
   StringReplace(data,"/","\\");
   return data+"\\MQL5\\Files\\"+InpFileClaim;
}
void LogEaAlive(){
   datetime now=TimeLocal();
   if(g_lastAliveLog>0&&now-g_lastAliveLog<10)return;
   g_lastAliveLog=now;
   bool connected=TerminalInfoInteger(TERMINAL_CONNECTED);
   bool accountAllowed=AccountInfoInteger(ACCOUNT_TRADE_ALLOWED);
   bool accountExpert=AccountInfoInteger(ACCOUNT_TRADE_EXPERT);
   bool tradeAllowed=g_configValid&&connected&&TerminalInfoInteger(TERMINAL_TRADE_ALLOWED)&&MQLInfoInteger(MQL_TRADE_ALLOWED)&&accountAllowed&&accountExpert&&ClaimModeMatches();
   PrintFormat("EA_ALIVE tick_count=%I64d connected=%s account_trade_allowed=%s account_trade_expert=%s trade_allowed=%s claim_path=%s claim_ts=%I64d",
      g_claimTick,connected?"true":"false",accountAllowed?"true":"false",accountExpert?"true":"false",tradeAllowed?"true":"false",EaClaimAbsolutePath(),(long)TimeCurrent());
}
void LogClaimRefresh(bool connected,bool accountAllowed,bool accountExpert,bool tradeAllowed,long claimTs,long tickCount){
   if(g_claimLogInit&&connected==g_claimLogConnected&&accountAllowed==g_claimLogAccount&&accountExpert==g_claimLogExpert&&tradeAllowed==g_claimLogTrade)return;
   g_claimLogInit=true;g_claimLogConnected=connected;g_claimLogAccount=accountAllowed;g_claimLogExpert=accountExpert;g_claimLogTrade=tradeAllowed;
   PrintFormat("CLAIM_REFRESH connected=%s account_trade_allowed=%s account_trade_expert=%s trade_allowed=%s claim_ts=%I64d tick_count=%I64d",
      connected?"true":"false",accountAllowed?"true":"false",accountExpert?"true":"false",tradeAllowed?"true":"false",claimTs,tickCount);
}

string SizingJson(){
   string sym=g_sizeSymbol!=""?g_sizeSymbol:Symbol();
   double bal=AccountInfoDouble(ACCOUNT_BALANCE),eq=AccountInfoDouble(ACCOUNT_EQUITY);
   double base=MathMin(bal,eq); double budget=g_sizeRiskBudget>0?g_sizeRiskBudget:(base>0?base*g_riskPercent/100.0:0);
   double cap=ScalingEligible()?g_maxVolume:g_initialVolume;
   return StringFormat("{\"symbol\":\"%s\",\"risk_percent\":%.4f,\"risk_budget\":%.2f,\"balance\":%.2f,\"equity\":%.2f,\"margin\":%.2f,\"free_margin\":%.2f,\"margin_level\":%.2f,\"leverage\":%d,\"contract_size\":%.8f,\"tick_value\":%.8f,\"tick_size\":%.10f,\"volume_min\":%.8f,\"volume_max\":%.8f,\"volume_step\":%.8f,\"volume_cap\":%.8f,\"calculated_lot\":%.8f,\"required_margin\":%.2f,\"sl_distance\":%.10f,\"margin_ok\":%s,\"account_currency\":\"%s\",\"margin_mode\":%I64d,\"swap_long\":%.8f,\"swap_short\":%.8f,\"swap_mode\":%I64d,\"reason\":\"%s\"}",
      Esc(sym),g_riskPercent,budget,bal,eq,AccountInfoDouble(ACCOUNT_MARGIN),AccountInfoDouble(ACCOUNT_MARGIN_FREE),AccountInfoDouble(ACCOUNT_MARGIN_LEVEL),(int)AccountInfoInteger(ACCOUNT_LEVERAGE),
      SymbolInfoDouble(sym,SYMBOL_TRADE_CONTRACT_SIZE),SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_VALUE),SymbolInfoDouble(sym,SYMBOL_TRADE_TICK_SIZE),
      SymbolInfoDouble(sym,SYMBOL_VOLUME_MIN),SymbolInfoDouble(sym,SYMBOL_VOLUME_MAX),SymbolInfoDouble(sym,SYMBOL_VOLUME_STEP),cap,
      g_sizeLot,g_sizeMargin,g_sizeSlDistance,g_sizeMarginOk?"true":"false",
      Esc(AccountInfoString(ACCOUNT_CURRENCY)),AccountInfoInteger(ACCOUNT_MARGIN_MODE),
      SymbolInfoDouble(sym,SYMBOL_SWAP_LONG),SymbolInfoDouble(sym,SYMBOL_SWAP_SHORT),
      SymbolInfoInteger(sym,SYMBOL_SWAP_MODE),Esc(g_sizeReason));
}
bool WriteClaimFile(){
   if(!g_fileBridge)return false;
   string symbol=ActiveChartSymbol();
   if(symbol=="")symbol=Symbol();
   string period=ActiveChartTimeframeLabel();
   double balance=AccountInfoDouble(ACCOUNT_BALANCE),equity=AccountInfoDouble(ACCOUNT_EQUITY);
   bool terminalTradeAllowed=TerminalInfoInteger(TERMINAL_TRADE_ALLOWED);
   bool mqlTradeAllowed=MQLInfoInteger(MQL_TRADE_ALLOWED);
   bool accountTradeAllowed=AccountInfoInteger(ACCOUNT_TRADE_ALLOWED);
   bool accountTradeExpert=AccountInfoInteger(ACCOUNT_TRADE_EXPERT);
   bool eaTradeAllowed=terminalTradeAllowed&&mqlTradeAllowed;
   bool connected=TerminalInfoInteger(TERMINAL_CONNECTED);
   bool modeMatch=ClaimModeMatches();
   string actualMode=ClaimActualMode();
   long symbolTradeMode=(long)SymbolInfoInteger(symbol,SYMBOL_TRADE_MODE);
   bool tradeAllowed=connected&&terminalTradeAllowed&&mqlTradeAllowed&&accountTradeAllowed&&accountTradeExpert&&modeMatch&&g_configValid; // permission, not RUNNING state: START must be allowed while STOPPED
   // Per-symbol news evidence for the bridge forex gate, cached 60s:
   // CLEAR = no high-impact event within +/-15m for that symbol.
   if(TimeGMT()-g_newsMapAt>=60&&ArraySize(g_symbols)>0){
      string map="{"; bool firstMap=true;
      for(int ni=0;ni<ArraySize(g_symbols);ni++){
         NewsClear(g_symbols[ni]);
         if(!firstMap)map+=",";
         firstMap=false;
         map+="\""+Esc(g_symbols[ni])+"\":\""+Esc(g_newsStatus)+"\"";
      }
      g_newsMapJson=map+"}"; g_newsMapAt=TimeGMT();
   }
   double dailyPnl=0; bool dailyPnlOk=BotProfitToday(dailyPnl);
   string dailyPnlJson=dailyPnlOk?DoubleToString(dailyPnl,2):"null";
   long claimTs=(long)TimeCurrent();
   long claimTsGmt=(long)TimeGMT();
   long tsLocal=(long)TimeLocal();
   long nextTick=g_claimTick+1;
   string body=StringFormat("{\"login\":%I64d,\"server\":\"%s\",\"mode\":\"%s\",\"broker\":\"%s\",\"symbol\":\"%s\",\"period\":\"%s\",\"balance\":%.2f,\"equity\":%.2f,\"ts\":%I64d,\"claim_ts\":%I64d,\"claim_ts_gmt\":%I64d,\"tick_count\":%I64d,\"actual_mode\":\"%s\",\"mode_match\":%s,\"company\":\"%s\",\"currency\":\"%s\",\"trading_enabled\":%s,\"terminal_trade_allowed\":%s,\"mql_trade_allowed\":%s,\"account_trade_allowed\":%s,\"account_trade_expert\":%s,\"symbol_trade_mode\":%d,\"symbol_trade_mode_text\":\"%s\",\"ea_trade_allowed\":%s,\"connected\":%s,\"trade_allowed\":%s,\"ea_state\":\"%s\",\"margin\":%.2f,\"free_margin\":%.2f,\"margin_level\":%.2f,\"leverage\":%d,\"profit\":%.2f,\"sizing\":%s,\"last_error\":\"%s\",\"last_reason\":\"%s\",\"sig_state\":\"%s\",\"scan_cursor\":%d,\"symbols_total\":%d,\"strategy\":\"%s\",\"positions\":%s,\"closed_deals\":%s,\"broker_quotes\":%s,\"broker_candles\":%s,\"history_scope\":\"BOT_MANAGED_MAGIC_90D_MAX100\",\"managed_positions\":%d,\"live_lease_valid\":%s,\"symbols\":%s,\"orders\":%s,\"max_concurrent_positions\":%d,\"risk_percent\":%.4f,\"scan_only\":%s,\"daily_pnl\":%s,\"news_status\":\"%s\",\"news_event_ms\":%I64d,\"news_by_symbol\":%s,\"scanner\":%s}",
      (long)AccountInfoInteger(ACCOUNT_LOGIN),Esc(AccountInfoString(ACCOUNT_SERVER)),Esc(g_expectedAccountMode),Esc(g_broker),Esc(symbol),Esc(period),balance,equity,tsLocal,claimTs,claimTsGmt,nextTick,Esc(actualMode),modeMatch?"true":"false",Esc(AccountInfoString(ACCOUNT_COMPANY)),Esc(AccountInfoString(ACCOUNT_CURRENCY)),g_tradingEnabled?"true":"false",terminalTradeAllowed?"true":"false",mqlTradeAllowed?"true":"false",accountTradeAllowed?"true":"false",accountTradeExpert?"true":"false",(int)symbolTradeMode,Esc(SymbolTradeModeText(symbolTradeMode)),eaTradeAllowed?"true":"false",connected?"true":"false",tradeAllowed?"true":"false",Esc(g_state),AccountInfoDouble(ACCOUNT_MARGIN),AccountInfoDouble(ACCOUNT_MARGIN_FREE),AccountInfoDouble(ACCOUNT_MARGIN_LEVEL),(int)AccountInfoInteger(ACCOUNT_LEVERAGE),AccountInfoDouble(ACCOUNT_PROFIT),SizingJson(),Esc(g_lastError),Esc(g_lastReason),Esc(g_sigState),g_scanCursor,ArraySize(g_symbols),Esc(g_strategy),PositionsJson(),DealsJson(),BrokerQuotesJson(),BrokerCandlesJson(),CountOurPositions(),(g_expectedAccountMode=="LIVE"&&g_liveAuthorizedUntil>TimeGMT())?"true":"false",JsonArray(g_symbols),OrdersJson(),g_maxConcurrent,g_riskPercent,g_scanOnly?"true":"false",dailyPnlJson,Esc(g_newsStatus),g_newsEventMs,g_newsMapJson,AplusScannerJson());
   bool ok=AtomicWrite(InpFileClaim,body);
   if(ok){
      g_claimTick=nextTick;
      LogClaimRefresh(connected,accountTradeAllowed,accountTradeExpert,tradeAllowed,claimTs,nextTick);
      g_lastHeartbeatAcceptedUtc=claimTsGmt;g_lastAuthenticatedBridgeUtc=claimTsGmt;
   }
   return ok;
}
// Conveyed LIVE lease: the Bridge writes the server lease (typed CONFIRM
// REAL TRADE, bound login/server) into each file command after its own
// server-side gate. The EA accepts it only bound to this exact terminal
// identity and unexpired; anything else clears the lease (fail closed).
bool ApplyConveyedLiveLease(string body){
   if(g_expectedAccountMode!="LIVE"){g_liveAuthorizedUntil=0;return true;}
   long until=(long)JNum(body,"live_authorized_until",0);
   string login=JStr(body,"live_authorized_login","");
   string server=JStr(body,"live_authorized_server","");
   bool ok=until>0&&(datetime)until>TimeGMT()&&login==g_expectedLogin&&
      server==g_expectedServer&&AccountIdentityMatches();
   g_liveAuthorizedUntil=ok?(datetime)until:0;
   return ok;
}
bool FileStartReady(string &syms[],string &tfs[],string &why){
   if(!g_configValid){why="EA config invalid; START blocked";return false;}
   if(!g_startupRecoveryReady){why="Startup broker snapshot/journals not reconciled; START withheld";return false;}
   if(!AccountIdentityMatches()){why="Terminal identity/mode does not match provisioned profile; START blocked";return false;}
   // Scan-only places no order (Place refuses): identity + connection
   // still required, trade permission is execution-only.
   if(!TerminalInfoInteger(TERMINAL_CONNECTED)||
      (!g_scanOnly&&(!MQLInfoInteger(MQL_TRADE_ALLOWED)||
      !AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)))){
      why="Terminal/account trade permission unavailable; START blocked";return false;}
   if(!g_scanOnly&&(AccountInfoDouble(ACCOUNT_BALANCE)<=0||AccountInfoDouble(ACCOUNT_EQUITY)<=0)){
      why="Invalid account snapshot; START blocked";return false;}
   if(g_expectedAccountMode=="LIVE"&&!g_scanOnly&&
      (g_liveAuthorizedUntil<=0||TimeGMT()>=g_liveAuthorizedUntil)){
      why="LIVE lease absent/expired in EA; type CONFIRM REAL TRADE for this account";return false;}
   for(int si=0;si<ArraySize(syms);si++){
      string depthWhy;
      if(!CandleDepthOk(syms[si],depthWhy)){
         why="Insufficient candle depth: "+depthWhy;return false;}
      MqlTick tq;
      if(!SymbolInfoTick(syms[si],tq)||tq.bid<=0||tq.ask<=tq.bid||!QuoteFresh(syms[si],tq)){
         why="Stale quote for "+syms[si]+"; START blocked";return false;}
   }
   if(!g_scanOnly&&!RiskDayOK()){why="DAILY RISK GUARD: START blocked";return false;}
   why="";return true;
}
// HTF Demo test gate (2026-12-29): Demo only, blended RR>=1.5
// (TP2R>=2.0), cost_R=1.2*spread/risk<=0.10, actual risk incl.
// spread <= $6.01 budget. No net-RR2/Plan C/trail truncation here:
// management is the registered HTF_PARTIAL_BE_1R plan only.
bool HtfDemoGate(string sym,string side,double vol,double entry,double sl,double tp){
   if(g_expectedAccountMode!="DEMO"){g_lastError="FILECMD HTF_DEMO_TEST LIVE hard-refused";return false;}
   if(entry<=0){g_lastError="FILECMD HTF_DEMO_TEST planned_entry required";return false;}
   double riskDist=MathAbs(entry-sl),tpDist=MathAbs(tp-entry);
   if(riskDist<=0||tpDist<=0){g_lastError="FILECMD HTF_DEMO_TEST invalid SL/TP distance";return false;}
   double blended=0.5+0.5*(tpDist/riskDist);
   if(blended<1.5-0.001){g_lastError="FILECMD HTF_DEMO_TEST blended RR "+DoubleToString(blended,3)+" < 1.5";return false;}
   MqlTick q; if(!SymbolInfoTick(sym,q)||q.bid<=0||q.ask<=q.bid){g_lastError="FILECMD HTF_DEMO_TEST no valid quote";return false;}
   double costR=1.2*(q.ask-q.bid)/riskDist;
   if(costR>0.10){g_lastError="FILECMD HTF_DEMO_TEST cost_R "+DoubleToString(costR,3)+" > 0.10";return false;}
   double loss=0,spreadVal=0;
   ENUM_ORDER_TYPE ot=(side=="BUY")?ORDER_TYPE_BUY:ORDER_TYPE_SELL;
   if(!OrderCalcProfit(ot,sym,vol,entry,sl,loss)||loss>=0){g_lastError="FILECMD HTF_DEMO_TEST risk calc failed";return false;}
   if(!OrderCalcProfit(ot,sym,vol,q.bid,q.ask,spreadVal)){g_lastError="FILECMD HTF_DEMO_TEST spread calc failed";return false;}
   double riskUsd=MathAbs(loss)+MathAbs(spreadVal);
   if(riskUsd>6.01){g_lastError="FILECMD HTF_DEMO_TEST risk $"+DoubleToString(riskUsd,2)+" > $6.00 budget";return false;}
   PrintFormat("HTF_DEMO_GATE ALLOW %s %s vol=%.2f risk_usd=%.2f blended=%.3f cost_r=%.3f",side,sym,vol,riskUsd,blended,costR);
   return true;
}
void PollFileCommand(){
   if(!g_fileBridge||!FileIsExist(InpFileCommand))return;
   int h=FileOpen(InpFileCommand,FILE_READ|FILE_TXT|FILE_ANSI);
   if(h==INVALID_HANDLE)return;
   string body="";
   while(!FileIsEnding(h))body+=FileReadString(h);
   FileClose(h);
   FileDelete(InpFileCommand);
   string action=JStr(body,"action");
   if(action=="")return;
   string requestId=JStr(body,"request_id","");
   long issuedAt=(long)JNum(body,"issued_at",0);
   // Freshness + replay: stale file commands never execute; each
   // request_id executes at most once (persisted seen-set).
   if(issuedAt<=0||(long)TimeGMT()-issuedAt>120||issuedAt-(long)TimeGMT()>30){
      g_lastError="FILECMD stale/future command rejected action="+action;WriteClaimFile();return;}
   if(requestId!=""&&Seen("FILECMD|"+requestId)){
      g_lastError="FILECMD duplicate request_id rejected action="+action;WriteClaimFile();return;}
   if(requestId!=""&&!Remember("FILECMD|"+requestId)){
      g_lastError="FILECMD dedup journal failed; command withheld action="+action;WriteClaimFile();return;}
   ApplyConveyedLiveLease(body);
   string requested=JStr(body,"trading_enabled","");
   if(action=="START"||action=="RESUME"||action=="ENABLE_TRADING"){
      string cfgobj=ConfigObject(body);
      string why;string syms[],tfs[];double risk,daily;int concurrent;
      bool haveCfg=(cfgobj!=""&&cfgobj!="{}");
      if(haveCfg){
         if(!ValidConfig(cfgobj,syms,tfs,risk,daily,concurrent,why)||
            !ExpandMarketWatchSymbols(syms,why)){
            g_tradingEnabled=false;g_state="STOPPED";g_lastError=why;
         }else if(!FileStartReady(syms,tfs,why)){
            g_tradingEnabled=false;g_state="STOPPED";g_lastError=why;
         }else{
            ArrayCopy(g_symbols,syms);ArrayCopy(g_tfs,tfs);
            g_riskPercent=risk;g_dailyLossPercent=daily;g_maxConcurrent=concurrent;
            g_tradingEnabled=true;g_state="RUNNING";g_lastError="";
            g_lastReason="Started via file bridge; universe resolved "+
               IntegerToString(g_universeResolved)+"/17"+
               (g_universeMissing>0?" missing: "+g_universeDetail:"");
         }
      }else if(action=="RESUME"&&ArraySize(g_symbols)>0){
         ArrayCopy(syms,g_symbols);ArrayCopy(tfs,g_tfs);
         if(FileStartReady(syms,tfs,why)){
            g_tradingEnabled=true;g_state="RUNNING";g_lastError="";
         }else{g_tradingEnabled=false;g_state="STOPPED";g_lastError=why;}
      }else{
         g_tradingEnabled=false;g_state="STOPPED";
         g_lastError="START without validated config rejected (no stale-symbol start)";
      }
   }else if(action=="STOP"||action=="EMERGENCY_STOP"){
      g_tradingEnabled=false;g_liveAuthorizedUntil=0;
      string outcome,msg;StopAndCloseBotTrades(outcome,msg);
   }else if(action=="PAUSE"){
      g_tradingEnabled=false;
      g_state="PAUSED";
   }else if(action=="CLOSE_POSITION_SELECTED"||action=="CLOSE_ALL"){
      // Magic scope: only Bot-owned positions, exact ticket/position-id
      // match (never substring, never manual/other-EA positions).
      // CLOSE_ALL means all Bot-owned positions in the exact snapshot.
      string cfg=ConfigObject(body);
      string ticketsJson=JArray(cfg,"tickets");
      int closed=0,failed=0,matched=0;
      for(int i=PositionsTotal()-1;i>=0;i--){
         ulong ticket=PositionGetTicket(i);if(ticket==0)continue;
         if((ulong)PositionGetInteger(POSITION_MAGIC)!=(ulong)InpMagic)continue;
         ulong pid=(ulong)PositionGetInteger(POSITION_IDENTIFIER);
         bool listed=StringFind(ticketsJson,"\""+IntegerToString((long)ticket)+"\"")>=0||
                     StringFind(ticketsJson,"\""+IntegerToString((long)pid)+"\"")>=0;
         if(!listed)continue;
         matched++;
         if(trade.PositionClose(ticket)&&!PositionSelectByTicket(ticket))closed++;
         else failed++;
      }
      if(matched==0)g_lastError="FILECMD close: no Bot-owned position matches the exact ticket snapshot";
      else if(failed>0)g_lastError="FILECMD close failed for "+IntegerToString(failed)+
         " Bot-owned position(s): "+trade.ResultRetcodeDescription();
      else{g_lastError="";g_lastReason="Closed "+IntegerToString(closed)+" Bot-owned position(s) from app";}
   }else if(action=="CANCEL_PENDING_SELECTED"||action=="CANCEL_EA_PENDING"){
      string cfg=ConfigObject(body);string ticketsJson=JArray(cfg,"tickets");
      int cancelled=0,failed=0,matched=0;
      for(int i=OrdersTotal()-1;i>=0;i--){
         ulong ticket=OrderGetTicket(i);if(ticket==0)continue;
         if(OrderGetInteger(ORDER_MAGIC)!=(long)InpMagic||!PendingType(OrderGetInteger(ORDER_TYPE)))continue;
         if(action=="CANCEL_PENDING_SELECTED"&&
            StringFind(ticketsJson,"\""+IntegerToString((long)ticket)+"\"")<0)continue;
         matched++;
         if(trade.OrderDelete(ticket)&&!OrderSelect(ticket))cancelled++;else failed++;
      }
      if(matched==0)g_lastError="FILECMD cancel: no Bot-owned pending order matches";
      else if(failed>0)g_lastError="FILECMD cancel failed for "+IntegerToString(failed)+" order(s)";
      else{g_lastError="";g_lastReason="Cancelled "+IntegerToString(cancelled)+" Bot-owned pending order(s)";}
   }else if(action=="TIGHTEN_POSITION_SL"){
      // Same gated path as HTTP: magic scope, monotonic tighten only,
      // stops/freeze distance, journaled intent, TP unchanged.
      string cfg=ConfigObject(body);string outcome,msg;
      ExecutePhonePositionStopTighten(cfg,requestId,requestId,outcome,msg);
      if(outcome=="APPLIED"){g_lastError="";g_lastReason=msg;}
      else g_lastError="FILECMD tighten "+outcome+": "+msg;
   }else if(action=="PLACE_MARKET_ORDER"&&JStr(ConfigObject(body),"htf_demo_test","")=="true"&&JStr(ConfigObject(body),"test_label","")=="HTF_DEMO_TEST"){
      // HTF Demo test exception (2026-12-29): DEMO only, exact
      // HTF_PARTIAL_BE_1R plan, risk<=0.25%; may pass while
      // autonomous entries stay scan-only/paused, never flips
      // g_scanOnly. Identity/permissions/stops/daily/news/forex
      // gates re-checked here, then HtfDemoGate (blended RR>=1.5,
      // cost_R<=0.10, risk incl. spread <=$6.01).
      string cfg=ConfigObject(body); string sym=JStr(cfg,"symbol",""); string side=JStr(cfg,"side","");
      double vol=JNum(cfg,"requested_volume",0),sl=JNum(cfg,"stop_loss",0),tp=JNum(cfg,"take_profit",0);
      double htfEntry=JNum(cfg,"planned_entry",0);
      MqlTick oq; bool haveTick=SymbolSelect(sym,true)&&SymbolInfoTick(sym,oq)&&oq.bid>0&&oq.ask>oq.bid;
      bool stopsOk=haveTick&&((side=="BUY"&&sl<oq.ask&&tp>oq.ask)||(side=="SELL"&&tp<oq.bid&&sl>oq.bid));
      if(g_expectedAccountMode!="DEMO"||JStr(cfg,"account_mode","")!="DEMO"){
         g_lastError="FILECMD HTF_DEMO_TEST LIVE hard-refused: Demo only, no order submitted";}
      else if(JStr(cfg,"management_plan","")!="HTF_PARTIAL_BE_1R"){
         g_lastError="FILECMD HTF_DEMO_TEST requires HTF_PARTIAL_BE_1R plan";}
      else if(JNum(cfg,"risk_percent",0)>0.25+0.000000001||JNum(cfg,"risk_percent",0)<=0){
         g_lastError="FILECMD HTF_DEMO_TEST risk exceeds 0.25% cap";}
      else if(JStr(cfg,"account_login","")!=g_expectedLogin||JStr(cfg,"account_server","")!=g_expectedServer||!AccountIdentityMatches()){
         g_lastError="FILECMD HTF_DEMO_TEST account/server/mode mismatch";}
      else if(!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||
              !AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){
         g_lastError="FILECMD HTF_DEMO_TEST terminal/broker trade permission unavailable";}
      else if(sym==""||(side!="BUY"&&side!="SELL")||vol<0.01||sl<=0||tp<=0||!stopsOk){
         g_lastError="FILECMD HTF_DEMO_TEST invalid symbol/side/volume/SL/TP for current quote";}
      else if(!RiskDayOK()){
         g_lastError="FILECMD HTF_DEMO_TEST blocked: daily loss lock / daily risk data unavailable";}
      else if(!NewsClear(sym)){
         g_lastError="FILECMD HTF_DEMO_TEST blocked: "+g_newsDetail;}
      else if(!ForexGateMirror(sym,side=="BUY",side=="BUY"?oq.ask:oq.bid,sl,tp,
                               JNum(cfg,"risk_percent",0),vol,g_lastError)){
         g_lastError="FILECMD HTF_DEMO_TEST blocked: "+g_lastError;}
      else if(!HtfDemoGate(sym,side,vol,htfEntry,sl,tp)){/* g_lastError set by gate */}
      else{
         trade.SetExpertMagicNumber(InpMagic); trade.SetDeviationInPoints(InpDeviationPoints); trade.SetTypeFillingBySymbol(sym);
         bool ok=(side=="BUY")?trade.Buy(vol,sym,0,sl,tp,"DFX HTF DEMO"):trade.Sell(vol,sym,0,sl,tp,"DFX HTF DEMO");
         uint rc=trade.ResultRetcode();
         PrintFormat("HTF_DEMO_ORDER_RESULT ok=%d retcode=%u deal=%I64u order=%I64u %s",
            (int)ok,rc,trade.ResultDeal(),trade.ResultOrder(),trade.ResultRetcodeDescription());
         if(ok&&(rc==TRADE_RETCODE_DONE||rc==TRADE_RETCODE_PLACED)){
            ulong mticket=0;
            for(int i=PositionsTotal()-1;i>=0;i--){ulong tk=PositionGetTicket(i);
               if(tk>0&&PositionGetString(POSITION_SYMBOL)==sym&&
                  (ulong)PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic){mticket=tk;break;}}
            if(mticket>0){GlobalVariableSet("DFX_HTF_"+(string)mticket,1.0);
               GlobalVariableSet("DFX_RISK_"+(string)mticket,MathAbs(htfEntry-sl));
               GlobalVariablesFlush();}
            g_lastError="";g_lastReason="HTF_DEMO_TEST "+side+" "+sym+" placed ticket="+(string)mticket;
         }else g_lastError="FILECMD HTF_DEMO_TEST order failed retcode "+IntegerToString((int)rc)+": "+trade.ResultRetcodeDescription();
      }
   }else if(action=="PLACE_MARKET_ORDER"&&JStr(ConfigObject(body),"demo_test","")=="true"&&JStr(ConfigObject(body),"test_label","")=="DEMO_TEST"){
      // Narrow labelled DEMO TEST exception (2026-12-28): may pass
      // while autonomous entries stay scan-only/paused, and never
      // flips g_scanOnly. DEMO only, exactly 0.01 lot, exact
      // account identity and trade permissions re-checked here.
      // Every other order keeps the gated path below.
      string cfg=ConfigObject(body); string sym=JStr(cfg,"symbol",""); string side=JStr(cfg,"side","");
      double vol=JNum(cfg,"requested_volume",0),sl=JNum(cfg,"stop_loss",0),tp=JNum(cfg,"take_profit",0);
      MqlTick oq; bool haveTick=SymbolSelect(sym,true)&&SymbolInfoTick(sym,oq)&&oq.bid>0&&oq.ask>oq.bid;
      bool stopsOk=haveTick&&((side=="BUY"&&sl<oq.ask&&tp>oq.ask)||(side=="SELL"&&tp<oq.bid&&sl>oq.bid));
      if(g_expectedAccountMode!="DEMO"||JStr(cfg,"account_mode","")!="DEMO"||MathAbs(vol-0.01)>0.0000001){
         g_lastError="FILECMD DEMO_TEST requires DEMO mode and exactly 0.01 lot";}
      else if(JStr(cfg,"account_login","")!=g_expectedLogin||JStr(cfg,"account_server","")!=g_expectedServer||!AccountIdentityMatches()){
         g_lastError="FILECMD DEMO_TEST account/server/mode mismatch";}
      else if(!TerminalInfoInteger(TERMINAL_CONNECTED)||!MQLInfoInteger(MQL_TRADE_ALLOWED)||
              !AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)||!AccountInfoInteger(ACCOUNT_TRADE_EXPERT)){
         g_lastError="FILECMD DEMO_TEST terminal/broker trade permission unavailable";}
      else if(sym==""||(side!="BUY"&&side!="SELL")||sl<=0||tp<=0||!stopsOk){
         g_lastError="FILECMD DEMO_TEST invalid symbol/side/SL/TP for current quote";}
      else if(!RiskDayOK()){
         g_lastError="FILECMD DEMO_TEST blocked: daily loss lock / daily risk data unavailable";}
      else if(!NewsClear(sym)){
         g_lastError="FILECMD DEMO_TEST blocked: "+g_newsDetail;}
      else if(!ForexGateMirror(sym,side=="BUY",side=="BUY"?oq.ask:oq.bid,sl,tp,
                               JNum(cfg,"risk_percent",0),0.01,g_lastError)){
         g_lastError="FILECMD DEMO_TEST blocked: "+g_lastError;}
      else{
         trade.SetExpertMagicNumber(InpMagic); trade.SetDeviationInPoints(InpDeviationPoints); trade.SetTypeFillingBySymbol(sym);
         bool ok=(side=="BUY")?trade.Buy(0.01,sym,0,sl,tp,"DFX DEMO TEST"):trade.Sell(0.01,sym,0,sl,tp,"DFX DEMO TEST");
         uint rc=trade.ResultRetcode();
         PrintFormat("DEMO_TEST_ORDER_RESULT ok=%d retcode=%u deal=%I64u order=%I64u %s",
            (int)ok,rc,trade.ResultDeal(),trade.ResultOrder(),trade.ResultRetcodeDescription());
         if(ok&&(rc==TRADE_RETCODE_DONE||rc==TRADE_RETCODE_PLACED)){
            ulong mticket=0;
            for(int i=PositionsTotal()-1;i>=0;i--){ulong tk=PositionGetTicket(i);
               if(tk>0&&PositionGetString(POSITION_SYMBOL)==sym&&
                  (ulong)PositionGetInteger(POSITION_MAGIC)==(ulong)InpMagic){mticket=tk;break;}}
            g_lastError="";g_lastReason="DEMO_TEST "+side+" "+sym+" placed ticket="+(string)mticket;
         }else g_lastError="FILECMD DEMO_TEST order failed retcode "+IntegerToString((int)rc)+": "+trade.ResultRetcodeDescription();
      }
   }else if(action=="PLACE_MARKET_ORDER"){
      // Same gated path as HTTP: identity, LIVE lease, risk cap, fresh
      // quote deviation, news, then Place() cost/margin/dedup/journal.
      // No direct trade.Buy/Sell bypass exists in file mode outside
      // the narrow DEMO_TEST exception above.
      string cfg=ConfigObject(body);string outcome,msg;
      ExecutePhoneMarketOrder(cfg,requestId,outcome,msg);
      if(outcome=="APPLIED"){g_lastError="";g_lastReason=msg;}
      else g_lastError="FILECMD order "+outcome+": "+msg;
   }else{
      g_lastError="FILECMD unknown action rejected: "+action;
   }
   PrintFormat("DestinedFXTraderEA FILE COMMAND action=%s state=%s live_lease=%s",
      action,g_state,g_liveAuthorizedUntil>TimeGMT()?"valid":"none");
   WriteClaimFile();
}
void Heartbeat(){
   if(g_fileBridge){WriteClaimFile();return;}
   if(g_terminalToken=="")return;
   double effectiveMaxVolume=ScalingEligible()?g_maxVolume:g_initialVolume;
   string cfg=StringFormat("{\"ea_instance_id\":\"%s\",\"ea_started_at_ms\":%I64d,\"strategy\":\"%s\",\"symbols\":%s,\"timeframes\":%s,\"risk_percent\":%.4f,\"max_daily_loss_percent\":%.4f,\"max_concurrent_positions\":%d,\"initial_volume\":%.4f,\"max_volume\":%.4f,\"effective_max_volume\":%.4f,\"scaling_enabled\":%s,\"scaling_min_closed_trades\":%d,\"daily_risk_status\":\"%s\",\"daily_loss_used_percent\":%.4f,\"cost_model\":\"%s\",\"commission_per_lot\":%.8f,\"scan_only\":%s}",Esc(g_eaInstanceId),g_eaStartedAtMs,Esc(g_strategy),JsonArray(g_symbols),JsonArray(g_tfs),g_riskPercent,g_dailyLossPercent,g_maxConcurrent,g_initialVolume,g_maxVolume,effectiveMaxVolume,g_scalingEnabled?"true":"false",g_scalingMinClosedTrades,Esc(g_dailyRiskStatus),g_dailyRiskUsedPct,Esc(InpCostModel),InpCommissionPerLot,g_scanOnly?"true":"false");
   double bal=AccountInfoDouble(ACCOUNT_BALANCE),eq=AccountInfoDouble(ACCOUNT_EQUITY),mar=AccountInfoDouble(ACCOUNT_MARGIN),free=AccountInfoDouble(ACCOUNT_MARGIN_FREE),ml=AccountInfoDouble(ACCOUNT_MARGIN_LEVEL);
   double profitToday=0.0;
   string profitTodayJson=BotProfitToday(profitToday)?DoubleToString(profitToday,2):"null";
   string b=StringFormat("{\"state\":\"%s\",\"timestamp\":\"%s\",\"active_chart_symbol\":\"%s\",\"active_chart_timeframe\":\"%s\",\"terminal_connected\":%s,\"trade_allowed\":%s,\"news_verdict\":%s,\"account\":{\"login\":\"%I64d\",\"server\":\"%s\",\"company\":\"%s\",\"currency\":\"%s\",\"account_mode\":\"%s\",\"balance\":%.2f,\"equity\":%.2f,\"margin\":%.2f,\"free_margin\":%.2f,\"profit_today\":%s,\"margin_level\":%.2f,\"leverage\":%d},\"configuration\":%s,\"last_signal\":%s,\"last_error\":\"%s\",\"open_positions\":%s,\"active_orders\":%s,\"closed_deals\":%s,\"broker_quotes\":%s,\"broker_candles\":%s,\"sizing\":%s,\"scanner\":%s}",StateJson(),IsoUtc(TimeGMT()),Esc(ActiveChartSymbol()),ActiveChartTimeframeLabel(),TerminalInfoInteger(TERMINAL_CONNECTED)?"true":"false",(TerminalInfoInteger(TERMINAL_TRADE_ALLOWED)&&MQLInfoInteger(MQL_TRADE_ALLOWED)&&AccountInfoInteger(ACCOUNT_TRADE_ALLOWED)&&AccountInfoInteger(ACCOUNT_TRADE_EXPERT))?"true":"false",NewsJson(),AccountInfoInteger(ACCOUNT_LOGIN),Esc(AccountInfoString(ACCOUNT_SERVER)),Esc(AccountInfoString(ACCOUNT_COMPANY)),Esc(AccountInfoString(ACCOUNT_CURRENCY)),Esc(g_expectedAccountMode),bal,eq,mar,free,profitTodayJson,ml,AccountInfoInteger(ACCOUNT_LEVERAGE),cfg,LastSignalJson(),Esc(g_lastError),PositionsJson(),OrdersJson(),DealsJson(),BrokerQuotesJson(),BrokerCandlesJson(),SizingJson(),AplusScannerJson());
   string response=Api("POST","/v1/terminal/heartbeat",b);
   if(response!=""){
      static bool heartbeatLogged=false; if(!heartbeatLogged){heartbeatLogged=true; PrintFormat("DestinedFXTraderEA HEARTBEAT OK login=%I64d server=%s",(long)AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER));}
      g_liveAuthorizedUntil=(datetime)JNum(response,"live_authorized_until",0);
      g_lastHeartbeatAcceptedUtc=TimeGMT();
   }
}

// Replay export: if flag file exists, dump 40d M5/H1/H4 bars + spread for
// universe to Files/DestinedFX_replay.csv (real MT5 history, bar-based).
void ExportReplayBars(){
   if(!FileIsExist("DestinedFX_export_replay.txt"))return;
   int h=FileOpen("DestinedFX_replay.csv",FILE_WRITE|FILE_CSV|FILE_ANSI,",");
   if(h==INVALID_HANDLE)return;
   FileWrite(h,"symbol","tf","time","open","high","low","close","tick_volume","spread_points","digits","point");
   ENUM_TIMEFRAMES tfs[3]={PERIOD_M5,PERIOD_H1,PERIOD_H4};string tfn[3]={"M5","H1","H4"};
   for(int i=0;i<ArraySize(APLUS_UNIVERSE);i++){string sym,why;if(!ResolveTerminalSymbol(APLUS_UNIVERSE[i],sym,why))continue;
      int digits=(int)SymbolInfoInteger(sym,SYMBOL_DIGITS);
      double point=SymbolInfoDouble(sym,SYMBOL_POINT);
      for(int t=0;t<3;t++){MqlRates r[];ArraySetAsSeries(r,true);
         int need=t==0?12000:(t==1?1100:300);
         int got=CopyRates(sym,tfs[t],1,need,r);
         for(int k=got-1;k>=0;k--)
            FileWrite(h,sym,tfn[t],(long)r[k].time,DoubleToString(r[k].open,digits),DoubleToString(r[k].high,digits),
               DoubleToString(r[k].low,digits),DoubleToString(r[k].close,digits),(long)r[k].tick_volume,(long)r[k].spread,digits,DoubleToString(point,8));
      }}
   FileClose(h);FileDelete("DestinedFX_export_replay.txt");
   Print("REPLAY_EXPORT done");
}
int OnInit(){
   g_expectedLogin=InpExpectedLogin;
   g_expectedServer=InpExpectedServer;
   g_expectedAccountMode=InpExpectedAccountMode;
   g_bridgeBaseURL=InpBridgeURL!=""?InpBridgeURL:"http://127.0.0.1:8000";
   g_broker=InpBroker;
   g_pairingCode=InpPairingCode;
   g_scanOnly=InpScanOnly;
   LoadEaConfigFile();
   ExportReplayBars();
   StringToUpper(g_expectedAccountMode);
   // The file claim is the Bridge's only liveness proof. Write it before any
   // validation so a disabled Algo Trading flag is reported as trade_allowed=false,
   // not as a missing claim file. A mode conflict never removes the EA.
   g_fileBridge=InpFileBridge;
   bool claimWritten=false;
   if(g_fileBridge){
      g_terminalToken="FILE";
      g_terminalId="FILE";
      g_lastHeartbeatAcceptedUtc=TimeGMT();
      g_lastAuthenticatedBridgeUtc=TimeGMT();
      claimWritten=WriteClaimFile();
   }
   PrintFormat("DestinedFXTraderEA OnInit mode=%s trade_allowed=%s ea_trade_allowed=%s claim_written=%s claim=%s",
      g_expectedAccountMode,TerminalInfoInteger(TERMINAL_TRADE_ALLOWED)?"true":"false",MQLInfoInteger(MQL_TRADE_ALLOWED)?"true":"false",claimWritten?"true":"false",InpFileClaim);
   if(g_expectedAccountMode!="DEMO"&&g_expectedAccountMode!="LIVE"){
      string fallback=ServerAccountMode();
      if(fallback!="DEMO"&&fallback!="LIVE")fallback=BrokerAccountMode();
      if(fallback!="DEMO"&&fallback!="LIVE")fallback="DEMO";
      PrintFormat("EA_CONFIG_INVALID MODE missing in ExpertParameters/config: InpExpectedAccountMode='%s' config='%s' fallback=%s trading_enabled=false EA_STAYS_ALIVE",
         InpExpectedAccountMode,g_expectedAccountMode,fallback);
      g_expectedAccountMode=fallback;
      g_configValid=false;
   }
   string actualMode=ClaimActualMode();
   if(actualMode!=g_expectedAccountMode)PrintFormat("EA_MODE_WARNING expected=%s actual_mode=%s raw_mode=%s server=%s server_mode=%s; warning only, EA stays alive, trading_enabled=false",
      g_expectedAccountMode,actualMode,BrokerAccountMode(),AccountInfoString(ACCOUNT_SERVER),ServerAccountMode());
   PrintFormat("DestinedFXTraderEA OnInit login=%I64d server=%s mode=%s actual_mode=%s broker=%s bridge=%s token=%s pairing=%s scan_only=%s algo=%d mql_trade=%d",
      (long)AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER),g_expectedAccountMode,actualMode,g_broker,g_bridgeBaseURL,
      g_terminalToken!=""?"yes":"no",g_pairingCode!=""?"yes":"no",g_scanOnly?"true":"false",
      (int)TerminalInfoInteger(TERMINAL_TRADE_ALLOWED),(int)MQLInfoInteger(MQL_TRADE_ALLOWED));
   g_eaStartedAtMs=(long)TimeGMT()*1000;
   g_eaInstanceId=StringFormat("%I64d-%I64d-%d",(long)AccountInfoInteger(ACCOUNT_LOGIN),(long)GetMicrosecondCount(),(int)MathRand());
   bool strategyOk=InpStrategy=="smc-confluence-1.0.0"||InpStrategy=="ict-silver-bullet"||InpStrategy=="wyckoff-schematics"||InpStrategy=="supply-and-demand"||InpStrategy=="breakout-momentum"||InpStrategy=="mean-reversion"||InpStrategy=="trend-following"||InpStrategy=="liquidity-stop-hunts";
   if(!strategyOk){PrintFormat("EA_CONFIG_INVALID unsupported strategy=%s trading_enabled=false EA_STAYS_ALIVE",InpStrategy);g_configValid=false;}
   g_strategy=InpStrategy;
   bool inputOk=InpNewsFreshnessSeconds>=1&&InpNewsFreshnessSeconds<=120&&InpQuoteFreshnessSeconds>=1&&InpQuoteFreshnessSeconds<=120&&InpSlippageAllowancePoints>=1&&InpSlippageAllowancePoints<=1000&&Finite(InpInitialVolume)&&InpInitialVolume>0&&Finite(InpMaxVolume)&&InpMaxVolume>=InpInitialVolume&&InpScalingMinClosedTrades>=20;
   if(!inputOk){PrintFormat("EA_CONFIG_INVALID numeric inputs news=%d quote=%d slippage=%d initial=%.4f max=%.4f scaling=%d trading_enabled=false EA_STAYS_ALIVE",InpNewsFreshnessSeconds,InpQuoteFreshnessSeconds,InpSlippageAllowancePoints,InpInitialVolume,InpMaxVolume,InpScalingMinClosedTrades);g_configValid=false;}
   g_initialVolume=(Finite(InpInitialVolume)&&InpInitialVolume>0)?InpInitialVolume:0.01;
   g_maxVolume=(Finite(InpMaxVolume)&&InpMaxVolume>=g_initialVolume)?InpMaxVolume:g_initialVolume;
   g_scalingEnabled=InpScalingEnabled;g_scalingMinClosedTrades=InpScalingMinClosedTrades>=20?InpScalingMinClosedTrades:20;
   if(!g_scanOnly&&!CostConfigurationValid()){PrintFormat("EA_CONFIG_INVALID cost model=%s commission=%.8f evidence_len=%d trading_enabled=false EA_STAYS_ALIVE",InpCostModel,InpCommissionPerLot,StringLen(Trim(InpCostEvidence)));g_configValid=false;}
   bool riskOk=Finite(InpRiskPercent)&&InpRiskPercent>0&&InpRiskPercent<=1&&Finite(InpMaxDailyLossPercent)&&InpMaxDailyLossPercent>0&&InpMaxDailyLossPercent<=2.0&&InpMaxConcurrentPositions>=1;
   if(!riskOk){PrintFormat("EA_CONFIG_INVALID risk=%.4f daily=%.4f concurrent=%d trading_enabled=false EA_STAYS_ALIVE",InpRiskPercent,InpMaxDailyLossPercent,InpMaxConcurrentPositions);g_configValid=false;}
   g_riskPercent=(Finite(InpRiskPercent)&&InpRiskPercent>0&&InpRiskPercent<=1)?InpRiskPercent:0.25;
   g_dailyLossPercent=(Finite(InpMaxDailyLossPercent)&&InpMaxDailyLossPercent>0&&InpMaxDailyLossPercent<=1.0)?InpMaxDailyLossPercent:1.0;
   g_maxConcurrent=InpMaxConcurrentPositions>=1?InpMaxConcurrentPositions:2;
   SplitCsv(InpSymbols,g_symbols);SplitCsv(InpTimeframes,g_tfs);
   string autoWhy="";
   if(!ExpandMarketWatchSymbols(g_symbols,autoWhy)){PrintFormat("EA_CONFIG_INVALID symbols=%s reason=%s trading_enabled=false EA_STAYS_ALIVE",InpSymbols,autoWhy);ArrayResize(g_symbols,0);g_configValid=false;}
   LoadState();
   if(g_fileBridge){
      WriteClaimFile();
      PrintFormat("DestinedFXTraderEA FILE BRIDGE claim=%s command=%s claim_abs=%s",InpFileClaim,InpFileCommand,EaClaimAbsolutePath());
   }
   g_stopCloseoutPending=GlobalVariableCheck(StopCloseoutKey())&&GlobalVariableGet(StopCloseoutKey())>0.5;
   if(g_stopCloseoutPending){g_state="STOPPED";g_lastError="Persisted Bot STOP close-out is pending; retries will continue while MT5 is connected";g_lastReason=g_lastError;}
   if(!g_fileBridge&&(g_terminalToken==""||g_pairingCode!="")){
      PrintFormat("DestinedFXTraderEA CLAIM START login=%I64d server=%s mode=%s actual_mode=%s broker=%s",(long)AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER),g_expectedAccountMode,actualMode,g_broker);
      Claim();
   }
   EventSetTimer(g_fileBridge?2:MathMax(1,InpPollSeconds));
   RefreshMainDiscovery();
   g_lastReason=g_configValid?"Initialized; Main discovery, broker synchronization and persisted-journal reconciliation required before START/RESUME or new orders":"EA alive with invalid config; trading_enabled=false until config is fixed";
   PrintFormat("EA_INIT_OK config_valid=%s mode=%s actual_mode=%s mode_match=%s claim=%s timer=%ds EA_STAYS_ALIVE",
      g_configValid?"true":"false",g_expectedAccountMode,actualMode,ClaimModeMatches()?"true":"false",EaClaimAbsolutePath(),g_fileBridge?2:MathMax(1,InpPollSeconds));
   LogEaAlive();
   return INIT_SUCCEEDED;
}
void OnDeinit(const int reason){EventKillTimer();}
bool StartupBrokerSnapshotReady(){
   if(!g_journalsLoaded||!TerminalInfoInteger(TERMINAL_CONNECTED)||!AccountIdentityMatches()){static datetime _l=0;if(TimeLocal()-_l>=30){_l=TimeLocal();PrintFormat("STARTUP_NOT_READY journals=%s connected=%d identity=%d last_error=%s",g_journalsLoaded?"true":"false",(int)TerminalInfoInteger(TERMINAL_CONNECTED),AccountIdentityMatches()?1:0,g_lastError);}return false;}
   datetime now=TimeCurrent();
   if(now<=0||!HistorySelect(now-86400*30,now)){PrintFormat("STARTUP_NOT_READY history now=%I64d err=%d",(long)now,GetLastError());return false;}
   for(int i=PositionsTotal()-1;i>=0;i--){ulong ticket=PositionGetTicket(i);if(ticket==0||!PositionSelectByTicket(ticket))return false;}
   for(int i=OrdersTotal()-1;i>=0;i--){ulong ticket=OrderGetTicket(i);if(ticket==0||!OrderSelect(ticket))return false;}
   // Reconciliation APIs read the terminal-synchronized broker history, positions, and orders.
   ReconcileOrder();
   ReconcileOperations();
   for(int j=0;j<ArraySize(g_opRequest);j++)if(g_opPhase[j]=="IN_PROGRESS"){PrintFormat("STARTUP_NOT_READY op_in_progress %s",g_opRequest[j]);return false;}
   for(int k=0;k<ArraySize(g_ackOutcomes);k++)if(g_ackOutcomes[k]=="IN_PROGRESS"){PrintFormat("STARTUP_NOT_READY ack_in_progress %s",g_processed[k]);return false;}
   if(!PersistOrderState()||!PersistOperations()){PrintFormat("STARTUP_NOT_READY persist err=%d",GetLastError());return false;}
   if(g_sigExecutionState=="SUBMISSION_INTENT"||g_sigExecutionState=="SUBMISSION_UNKNOWN"||g_sigExecutionState=="UNKNOWN_REQUIRES_RECONCILIATION"){PrintFormat("STARTUP_NOT_READY sig_state=%s",g_sigExecutionState);return false;}
   return true;
}
void OnTimer(){
   if(g_fileBridge){PollFileCommand();WriteClaimFile();}
   if(g_fileBridge)LogEaAlive();
   if(g_lastMainDiscoveryCheck==0||TimeGMT()-g_lastMainDiscoveryCheck>=20)RefreshMainDiscovery();
   if(!g_startupRecoveryReady)g_startupRecoveryReady=StartupBrokerSnapshotReady();
   RetryPendingStopCloseout();
   if(!g_fileBridge&&g_terminalToken==""){if(g_state!="STOPPED"){if(!Claim()){static datetime lastClaimLog=0;if(TimeLocal()-lastClaimLog>=30){lastClaimLog=TimeLocal();PrintFormat("DestinedFXTraderEA waiting for claim login=%I64d server=%s reason=%s",(long)AccountInfoInteger(ACCOUNT_LOGIN),AccountInfoString(ACCOUNT_SERVER),g_lastReason);}}}return;}
   if(ArraySize(g_symbols)>0)NewsClear(g_symbols[0]);
   CancelNewsBlockedPendingOrders();
   ProcessCommands();
   ReconcilePhonePositionStopState();
   if(!RiskDayOK()){
      if(DailyRiskLocked())DailyEmergencyExit();
      else if(g_state=="RUNNING"){
         g_state="STOPPED";
         g_lastError="DAILY RISK DATA UNAVAILABLE — trading stopped; broker P&L could not be verified";
         g_lastReason=g_lastError;
      }
   }
   ManageOpenPositions();
   ReconcileOrder();
   if(!PersistOrderState()){
      g_state="STOPPED";
      g_lastError="Periodic order-state journal persistence failed; new entries and dependent actions stopped";
      g_lastReason=g_lastError;
      return;
   }
   datetime now=TimeCurrent();
   if(now-g_lastHeartbeat>=MathMax(5,InpHeartbeatSeconds)){Heartbeat();g_lastHeartbeat=now;}
   ReconcileOperations();
   if(g_state=="RUNNING"&&(g_lastHeartbeatAcceptedUtc==0||TimeGMT()-g_lastHeartbeatAcceptedUtc>=HEARTBEAT_STALE_SECONDS)){
      g_state="STOPPED";
      string stopOutcome,stopMessage;StopAndCloseBotTrades(stopOutcome,stopMessage);
      g_lastError="No accepted heartbeat within HEARTBEAT_STALE_SECONDS=15; scanning stopped and Bot close-out is active: "+stopMessage;
      g_lastReason=g_lastError;
   }
   if(g_state=="RUNNING"&&now-g_lastScan>=MathMax(1,InpScanSeconds)){
      Scan();
      g_lastScan=now;
   }
}
datetime g_lastTickScan=0;
void OnTick(){
   // Tick-driven scan across every watched pair, throttled so a flood of
   // ticks cannot rebuild indicators: at most once per InpTickScanSeconds.
   // The slow timer scan stays as the safety net and still owns heartbeats.
   if(g_state!="RUNNING")return;
   datetime now=TimeCurrent();
   int throttle=MathMax(1,InpTickScanSeconds);
   if(g_lastTickScan>0&&now-g_lastTickScan<throttle)return;
   g_lastTickScan=now;
   if(now-g_lastScan>=throttle){Scan();g_lastScan=now;}
}
