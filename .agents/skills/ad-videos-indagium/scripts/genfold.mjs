import fs from 'fs';let s=5;const R=()=>{s=(s*1664525+1013904223)>>>0;return s/4294967296},ri=(a,b)=>a+Math.floor(R()*(b-a+1)),z=(n,w=2)=>String(n).padStart(w,'0');
let t=Date.UTC(2026,5,18,9,12,4,120);const o=[];const L=(l,tag,m,tid)=>{t+=ri(4,38);const d=new Date(t);o.push(`06-18 ${z(d.getUTCHours())}:${z(d.getUTCMinutes())}:${z(d.getUTCSeconds())}.${z(d.getUTCMilliseconds(),3)}  7204  ${tid} ${l} ${tag}: ${m}`)};
for(let b=1;b<=40;b++){const n=z(b);L('I','Upload',`batch ${n} start`,7231);for(let c=1;c<=5;c++){L('D','Disk',`read chunk ${c}, ${ri(400,512)} kB`,7240);L('D','Network',`sent chunk ${c} in ${ri(12,90)} ms`,7244)}
 if(b===27){L('W','Disk','write cache is full',7240);L('E','Upload',`batch ${n} failed, no space left`,7231)}else L('I','Upload',`batch ${n} done`,7231);t+=ri(200,900)}
fs.writeFileSync(process.argv[2],o.join('\n')+'\n');console.log(o.length)
