import fs from 'fs';
let seed=41;const R=()=>{seed=(seed*1664525+1013904223)>>>0;return seed/4294967296},ri=(a,b)=>a+Math.floor(R()*(b-a+1)),pick=a=>a[ri(0,a.length-1)];
const z=(n,w=2)=>String(n).padStart(w,'0'),p=(n,w)=>String(n).padStart(w,' ');
const ln=(ms,pid,tid,l,tag,m)=>{const d=new Date(ms);return `${z(d.getUTCMonth()+1)}-${z(d.getUTCDate())} ${z(d.getUTCHours())}:${z(d.getUTCMinutes())}:${z(d.getUTCSeconds())}.${z(d.getUTCMilliseconds(),3)} ${p(pid,5)} ${p(tid,5)} ${l} ${tag}: ${m}`};
// 1. a log with packages, for the filtering scenes
const A=20417,B=20655,SYS=1489,P='app.tidecart.';
const N=[[8,'V','SensorService',SYS,()=>`accel batch ${ri(16,64)} events`],[6,'D','WifiService',SYS,()=>`rssi=-${ri(41,72)} score=${ri(50,60)}`],[5,'D','BatteryStats',SYS,()=>`level=${ri(61,63)} temp=${ri(280,310)}`],[5,'I','ActivityManager',SYS,()=>`oom_adj ${ri(100,900)} for u0a${ri(100,300)}`],
 [6,'D',P+'net.Http',A,()=>`GET /v2/catalog/${ri(1,90)} 200 in ${ri(20,280)} ms`],[5,'D',P+'net.Heartbeat',A,()=>`ping ok, ${ri(8,60)} ms`],[2,'I',P+'net.Retry',A,()=>`attempt ${ri(1,2)} of 3`],[6,'V',P+'ui.ImageLoader',A,()=>`decoded thumb_${ri(1000,9999)} in ${ri(1,14)} ms`],[4,'D',P+'ui.Scroll',A,()=>`offset=${ri(0,9000)}`],
 [2,'I',P+'cart.Cart',A,()=>`price refresh, ${ri(1,5)} items`],[2,'D',P+'sync.Worker',B,()=>`tick, queue=${ri(0,6)}`]];
const bag=N.flatMap(n=>Array(n[0]).fill(n));let t=Date.UTC(2026,5,18,16,40,2,11);const o=[],TOT=48210;
for(let i=0;i<TOT;i++){t+=ri(2,34);const[,l,tag,pid,f]=pick(bag);const at=i-41000;
 const S={0:['W',P+'net.Retry',A,'timeout after 3000 ms, attempt 1 of 3'],4:['W',P+'net.Retry',A,'timeout after 3000 ms, attempt 2 of 3'],9:['W',P+'net.Retry',A,'timeout after 3000 ms, attempt 3 of 3'],11:['E',P+'net.Http',A,'POST /v2/checkout failed: timeout'],14:['E',P+'payment.Payment',A,'charge cancelled, no response from server'],17:['W',P+'sync.Worker',B,'upload postponed: timeout'],23:['W',P+'cart.Cart',A,'checkout left open after timeout']}[at];
 o.push(S?ln(t,S[2],S[2]+(S[2]===A?31:4),...[S[0],S[1],S[3]]):ln(t,pid,pid+ri(1,40),l,tag,f()))}
// names process 20417, so the app's PID window can show it
{const i=o.findIndex(l=>l.includes('ActivityManager: oom_adj'));o[i]=o[i].split('oom_adj')[0]+'Start proc 20417:app.tidecart/u0a282 for next-top-activity {app.tidecart/.MainActivity}'}
fs.writeFileSync('data/tidecart.log',o.join('\n')+'\n');
// 2. the server side of the empty-cart story, as JSON Lines
const T=Date.UTC(2026,5,18,14,21,45,204),js=[];for(let i=0;i<420;i++){const ms=T-420*180+i*180+ri(0,90);js.push({ts:new Date(ms).toISOString(),level:'info',logger:pick(['catalog-api','price-api','auth-api','cart-api']),msg:pick(['request served','cache hit','token accepted']),ms:ri(2,60)})}
const ev=[[-46,'warn','cart-db','replica is 3200 ms behind primary',{replica:'eu-2',lagMs:3200}],[-45,'warn','cart-api','cart 7F3A read from replica: 0 items',{cart:'7F3A',items:0}],[-44,'info','cart-api','GET /cart/7F3A 200',{cart:'7F3A',items:0}]].map(([d,level,logger,msg,x])=>({ts:new Date(T+d).toISOString(),level,logger,msg,...x}));
fs.writeFileSync('data/server.jsonl',[...js,...ev].sort((a,b)=>a.ts<b.ts?-1:1).map(x=>JSON.stringify(x)).join('\n')+'\n');
