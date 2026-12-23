import fs from 'fs';
let seed=77; const R=()=>{seed=(seed*1664525+1013904223)>>>0;return seed/4294967296}; const ri=(a,b)=>a+Math.floor(R()*(b-a+1)); const pick=a=>a[ri(0,a.length-1)];
const TOTAL=212480, CRASH=171300; const APP=18342;
const hx=n=>ri(0,16**n-1).toString(16).padStart(n,'0');
const N=[
 ['D','SurfaceFlinger',612,()=>`present fence ${ri(1e5,9e5)} signaled in ${ri(2,9)} ms`],
 ['D','AudioFlinger',701,()=>`mixer thread ${hx(6)} standby after ${ri(100,3000)} ms`],
 ['I','ActivityManager',1489,()=>`Start proc ${ri(19000,29999)}:app.example.job${ri(1,40)}/u0a${ri(100,300)} for service`],
 ['V','WindowManager',1489,()=>`Relayout Window{${hx(7)} u0} viewVisibility=0 req=1080x2424`],
 ['D','WifiService',1489,()=>`rssi=-${ri(41,72)} linkSpeed=${ri(200,866)} score=${ri(50,60)}`],
 ['D','ConnectivityService',1489,()=>`NetworkAgentInfo [WIFI () - ${ri(100,140)}] validation passed`],
 ['I','PowerManagerService',1489,()=>`Acquired wakelock tag=job:${ri(1000,9999)} flags=0x1`],
 ['D','BatteryStats',1489,()=>`level=${ri(61,63)} temp=${ri(280,310)} volt=${ri(3990,4120)}`],
 ['V','SensorService',1489,()=>`accel batch ${ri(16,64)} events, latency ${ri(1,12)} ms`],
 ['D','ImageLoader',APP,()=>`decoded thumb_${ri(1000,9999)}.webp ${ri(120,640)}x${ri(120,640)} in ${ri(1,14)} ms`],
 ['D','HttpClient',APP,()=>`<-- 200 /v2/catalog/page/${ri(1,90)} (${ri(20,280)} ms, ${ri(2,90)} kB)`],
 ['V','Recycler',APP,()=>`bind position=${ri(0,400)} viewType=${ri(1,4)}`],
 ['D','Analytics',APP,()=>`queued event scroll_depth=${ri(5,100)}`],
 ['I','Choreographer',APP,()=>`frame ${ri(1e5,9e5)} took ${ri(6,15)} ms`],
 ['W','GcMonitor',APP,()=>`background GC freed ${ri(1,18)} MB, paused ${ri(1,4)} ms`],
 ['D','LocationProvider',1489,()=>`fused fix accuracy=${ri(4,30)} m age=${ri(1,900)} ms`],
 ['W','InputDispatcher',1489,()=>`slow motion event dispatch ${ri(20,60)} ms`],
 ['V','NetStats',1489,()=>`uid=10${ri(100,300)} rx=${ri(100,99999)} tx=${ri(100,9999)}`]];
let t=Date.UTC(2026,5,18,14,2,11,204); const out=[];
const p=(n,w)=>String(n).padStart(w,' '), z=(n,w=2)=>String(n).padStart(w,'0');
const ln=(ms,pid,tid,l,tag,m)=>{const d=new Date(ms);return `${z(d.getUTCMonth()+1)}-${z(d.getUTCDate())} ${z(d.getUTCHours())}:${z(d.getUTCMinutes())}:${z(d.getUTCSeconds())}.${z(d.getUTCMilliseconds(),3)} ${p(pid,5)} ${p(tid,5)} ${l} ${tag}: ${m}`};
const tids={}; const noise=()=>{const [l,tag,pid,f]=pick(N);tids[tag]??=pid+ri(1,60);return ln(t,pid,tids[tag],l,tag,f())};
const M=APP,SY=APP+49,PA=APP+18; const C='cart=7F3A';
// [line index, tid, level, tag, message, ms before crash]
const S=[[-5200,M,'I','Cart',`${C} created`,41210],[-4700,M,'D','Cart',`${C} item added, sku 4410`,33870],[-3600,M,'D','Cart',`${C} item added, sku 2087`,24015],[-2500,M,'D','Cart',`${C} item added, sku 9113`,15502],
 [-900,M,'I','Checkout',`${C} opened with 3 items`,6120],[-120,SY,'I','SyncWorker',`${C} sync started`,880],[-60,M,'I','Checkout',`${C} pay tapped`,212],
 [-24,SY,'W','SyncWorker',`${C} server returned 0 items`,44],[-20,SY,'W','SyncWorker',`${C} overwriting local cart`,40],[-18,SY,'W','Cart',`${C} changed: 3 items to 0`,38],
 [-9,PA,'I','Payment',`${C} reading items`,12],[-5,PA,'E','Payment',`${C} nothing to charge`,6]];
const T0=t; const per=[]; // time axis: base ~ 24 minutes, crash time fixed
const Tcrash=T0+19*60e3+34e3; const map=new Map(S.map(s=>[CRASH+s[0],s]));
// anchors for monotone time interpolation
const an=[[0,T0],...S.map(s=>[CRASH+s[0],Tcrash-s[5]]),[CRASH,Tcrash],[TOTAL,Tcrash+5*60e3]]; let ai=0;
const st=['FATAL EXCEPTION: main',`Process: app.tidecart, PID: ${APP}`,`java.lang.IllegalStateException: ${C} is empty`,
 '\tat app.tidecart.payment.PaymentService.charge(PaymentService.kt:88)','\tat app.tidecart.checkout.CheckoutViewModel.pay(CheckoutViewModel.kt:142)','\tat app.tidecart.checkout.CheckoutScreen.onPayTapped(CheckoutScreen.kt:57)',
 '\tat android.view.View.performClick(View.java:7659)','\tat android.os.Handler.handleCallback(Handler.java:958)','\tat android.os.Looper.loop(Looper.java:294)','\tat android.app.ActivityThread.main(ActivityThread.java:8177)','\tat java.lang.reflect.Method.invoke(Native Method)'];
for(let i=0;i<TOTAL;i++){ while(ai<an.length-2&&i>=an[ai+1][0])ai++; const [a,ta]=an[ai],[b,tb]=an[ai+1]; t=Math.floor(ta+(tb-ta)*(i-a)/(b-a));
 if(i>=CRASH&&i<CRASH+st.length){out.push(ln(Tcrash,APP,APP,'E','AndroidRuntime',st[i-CRASH]));continue}
 const s=map.get(i); if(s){out.push(ln(Tcrash-s[5],APP,s[1],s[2],s[3],s[4]));continue}
 let nl=noise(); while(/7f3a/i.test(nl)) nl=noise(); out.push(nl);}
fs.writeFileSync(process.argv[2],out.join('\n')+'\n'); console.log(out.length,'lines;',out.filter(l=>l.includes('7F3A')).length,'with 7F3A');
