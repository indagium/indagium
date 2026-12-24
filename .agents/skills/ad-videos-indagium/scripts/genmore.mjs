// genmore.mjs: invented logs for the format and quick-tour Shorts: router.syslog, access.log, live.log (starts empty-ish; the scene appends to it)
import fs from 'fs';
let seed=4242;const R=()=>{seed=(seed*1664525+1013904223)>>>0;return seed/4294967296},ri=(a,b)=>a+Math.floor(R()*(b-a+1)),pick=a=>a[ri(0,a.length-1)],z=(n,w=2)=>String(n).padStart(w,'0');
let t=Date.UTC(2026,5,18,6,0,0);const iso=()=>new Date(t).toISOString();const S=[];
const sl=(pri,app,pid,id,m)=>S.push(`<${pri}>1 ${iso()} shop-gw-1 ${app} ${pid} ${id} - ${m}`);
for(let i=0;i<6000;i++){t+=ri(300,4000);const k=ri(0,9);
 if(k<4)sl(134,'dhcp',812,'LEASE',`lease renewed for 10.0.4.${ri(2,250)}`);else if(k<7)sl(135,'fw',640,'PASS',`allow tcp 10.0.4.${ri(2,250)} to port 443`);else if(k<9)sl(134,'ntp',512,'SYNC',`offset ${ri(1,40)/10} ms`);else sl(132,'wifi',733,'ROAM',`client moved, signal -${ri(48,79)} dBm`);
 if(i===5200){t+=40;sl(132,'uplink',455,'LINK','link quality is falling, 31 % lost');t+=900;sl(131,'uplink',455,'LINK','uplink is down');t+=1100;sl(132,'uplink',455,'LINK','using the backup line');t+=2300;sl(134,'uplink',455,'LINK','uplink is back')}}
fs.writeFileSync('data/router.syslog',S.join('\n')+'\n');
const A=[];let a=Date.UTC(2026,5,18,14,0,0);const M=['Jan','Feb','Mar','Apr','May','Jun'];
for(let i=0;i<5000;i++){a+=ri(20,700);const d=new Date(a);const e=R()<.012;const p=e?'/v2/pay':pick(['/v2/catalog/12','/v2/cart/7F3A','/img/mug.webp','/v2/price/881','/health']);A.push(`10.0.4.${ri(2,250)} - - [${z(d.getUTCDate())}/${M[d.getUTCMonth()]}/${d.getUTCFullYear()}:${z(d.getUTCHours())}:${z(d.getUTCMinutes())}:${z(d.getUTCSeconds())} +0000] "${e?'POST':'GET'} ${p} HTTP/1.1" ${e?503:pick([200,200,200,304])} ${ri(120,9000)} "-" "TideCart/4.2"`)}
fs.writeFileSync('data/access.log',A.join('\n')+'\n');console.log('syslog',S.length,'access',A.length);
