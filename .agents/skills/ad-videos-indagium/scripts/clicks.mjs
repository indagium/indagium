// clicks.mjs [video...]: every click seen on screen, and the nearest click sound in the music block (flags gaps over 0.15 s)
import fs from 'fs';import path from 'path';import {createRequire} from 'module';const S=import.meta.dirname,V=createRequire(import.meta.url)('./specs.js').VIDEOS;
for(const v of process.argv.slice(2).length?process.argv.slice(2):Object.keys(V)){const snd=[...V[v].music.click];for(const s of V[v].scenes){if(!s.cur)continue;const f=path.join(S,'rec',s.rec,'meta.json');if(!fs.existsSync(f)){console.log(v,'no recording',s.rec);continue}
 const c=JSON.parse(fs.readFileSync(f)).cursor,cl=c.flatMap((p,i)=>p[2]&&!(i&&c[i-1][2])?[i]:[]);
 for(const k of cl)for(let i=1;i<s.map.length;i++){const[a,fa]=s.map[i-1],[b,fb]=s.map[i];if(fb>fa&&k>=fa&&k<fb){const t=a+(k-fa)/(fb-fa)*(b-a),n=snd.reduce((q,x)=>Math.abs(x-t)<Math.abs(q-t)?x:q,1e9),g=Math.abs(n-t);console.log(v,s.rec,'frame',k,'at',t.toFixed(2),g>.15?`  <- no sound within 0.15 s (nearest ${n})`:'')}}}}
