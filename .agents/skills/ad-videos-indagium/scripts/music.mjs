// music.mjs <video> <out.wav>: original synth soundtrack, sections and synced effects come from specs.js
import fs from 'fs';import {createRequire} from 'module';const VID=createRequire(import.meta.url)('./specs.js').VIDEOS[process.argv[2]];
const SR=48000,DUR=VID.dur,N=SR*DUR,L=new Float32Array(N),Rr=new Float32Array(N),SL=new Float32Array(N),SRr=new Float32Array(N); // S* = reverb send
const TAU=Math.PI*2; let sd=9; const rnd=()=>{sd=(sd*1664525+1013904223)>>>0;return sd/2147483648-1};
const add=(i,v,p=0,s=0)=>{if(i<0||i>=N)return;const l=Math.cos((p+1)*Math.PI/4)*1.414,r=Math.sin((p+1)*Math.PI/4)*1.414;L[i]+=v*l;Rr[i]+=v*r;SL[i]+=v*l*s;SRr[i]+=v*r*s};
const at=t=>Math.round(t*SR), mf=m=>440*2**((m-69)/12);
const kicks=[];
function kick(t,g=.95){kicks.push(t);let ph=0;for(let n=0;n<SR*.32;n++){const x=n/SR,f=46+130*Math.exp(-x*38);ph+=TAU*f/SR;add(at(t)+n,Math.tanh(Math.sin(ph)*1.6)*Math.exp(-x*9)*g*.62+(n<120?rnd()*.12*(1-n/120):0))}}
function clap(t,g=.5){let b=0,l=0;for(let n=0;n<SR*.22;n++){const x=n/SR,w=rnd();b+=.28*(w-b);l+=.05*(b-l);const e=(x<.03?Math.abs(Math.sin(x*TAU*50)):1)*Math.exp(-x*20);add(at(t)+n,(b-l)*e*g*.9,.05,.35)}}
function hat(t,g=.2,d=60,p=.2){let h=0;for(let n=0;n<SR*.12;n++){const w=rnd();h+=.75*(w-h);add(at(t)+n,(w-h)*Math.exp(-n/SR*d)*g,p,.05)}}
function saw(ph){return 2*(ph-Math.floor(ph+.5))}
function pluck(t,m,g=.16,p=0,d=9,br=5200){const f=mf(m);let a=0,b=0;const o=[1,1.006,.994];for(let n=0;n<SR*.4;n++){const x=n/SR;let v=0;for(const k of o)v+=saw(x*f*k+k);v/=3;const c=1-Math.exp(-TAU*(300+br*Math.exp(-x*14))/SR);a+=c*(v-a);b+=c*(a-b);add(at(t)+n,b*Math.exp(-x*d)*Math.min(1,n/60)*g,p,.4)}}
const duck=new Float32Array(N).fill(1);
function bass(t,m,len,g=.34,dec=0){const f=mf(m);let a=0,b=0;for(let n=0;n<SR*len;n++){const i=at(t)+n;if(i>=N)break;const x=n/SR,e=Math.min(1,n/200)*Math.min(1,(SR*len-n)/(dec?SR:600))*Math.exp(-x*dec);const v=saw(x*f)*.6+saw(x*f*1.005)*.5+Math.sin(TAU*x*f)*.8;const c=1-Math.exp(-TAU*(180+520*Math.exp(-x*9))/SR);a+=c*(v-a);b+=c*(a-b);add(i,Math.tanh(b*1.5)*e*g*duck[i])}}
function pad(t,ms,len,g=.05,cut=900){const st=ms.map(()=>[Math.random?0:0,0]);let a=0,b=0,a2=0,b2=0;for(let n=0;n<SR*len;n++){const i=at(t)+n;if(i>=N)break;const x=n/SR,e=Math.min(1,x/.35)*Math.min(1,(len-x)/.5);let l=0,r=0;for(const m of ms){const f=mf(m);l+=saw(x*f*1.004+m)+saw(x*f*.997);r+=saw(x*f*1.006+m*.3)+saw(x*f*.995)}const c=1-Math.exp(-TAU*(cut*(1+.4*Math.sin(x*1.3)))/SR);a+=c*(l-a);b+=c*(a-b);a2+=c*(r-a2);b2+=c*(a2-b2);const k=e*g*duck[i];L[i]+=b*k;Rr[i]+=b2*k;SL[i]+=b*k*.5;SRr[i]+=b2*k*.5}}
function noise(t,len,g,up=true){let a=0,b=0;for(let n=0;n<SR*len;n++){const q=n/(SR*len),e=up?q*q:Math.exp(-q*5)*Math.min(1,n/400);const fc=up?300+7000*q*q:200+6000*(1-q)**2;const c=1-Math.exp(-TAU*fc/SR),w=rnd();a+=c*(w-a);b+=c*.35*(a-b);add(at(t)+n,(a-b)*e*g,Math.sin(q*6)*.5,.3)}}
function whoosh(t,len=.5,g=.3){let a=0,b=0;for(let n=0;n<SR*len;n++){const q=n/(SR*len),e=Math.sin(Math.PI*q)**2;const c=1-Math.exp(-TAU*(400+4500*Math.sin(Math.PI*q))/SR),w=rnd();a+=c*(w-a);b+=c*.3*(a-b);add(at(t-len/2)+n,(a-b)*e*g,q*1.6-.8,.25)}}
function impact(t,g=1){let ph=0,a=0;for(let n=0;n<SR*1.6;n++){const x=n/SR;ph+=TAU*(34+70*Math.exp(-x*9))/SR;a+=.08*(rnd()-a);add(at(t)+n,(Math.tanh(Math.sin(ph)*2)*Math.exp(-x*2.6)*.6+a*Math.exp(-x*7)*1.1)*g*Math.min(1,n/40),0,.35)}}
function tick(t,g=.25,f=2600){for(let n=0;n<SR*.03;n++){const x=n/SR;add(at(t)+n,(Math.sin(TAU*f*x)*.5+rnd()*.5)*Math.exp(-x*220)*g,0,.12)}}
function ding(t,m,g=.14){for(let n=0;n<SR*1.1;n++){const x=n/SR,f=mf(m);add(at(t)+n,(Math.sin(TAU*f*x)+.35*Math.sin(TAU*2.01*f*x)*Math.exp(-x*6))*Math.exp(-x*4.5)*g*Math.min(1,n/50),0,.6)}}
const ev=VID.music,K=ev.key||0,P=ev.parts,is=(...k)=>P.filter(p=>k.includes(p[0]));
// chord sets (triads, bass roots, arp order), all inside C major / A minor so one key offset moves everything
const PR={dark:{ch:[[57,60,64],[53,57,60],[48,55,64],[55,59,62]],root:[33,29,36,31],arp:[0,1,2,1,0,2,1,2],bp:[0,.25,.5,.75,1,1.25,1.5,1.75]},
 bright:{ch:[[48,55,64],[55,59,62],[57,60,64],[53,57,60]],root:[36,31,33,29],arp:[2,0,1,2,0,2,1,0],bp:[.25,.5,.75,1.25,1.5,1.75],stab:1},
 drive:{ch:[[57,60,64],[55,59,62],[53,57,60],[52,59,64]],root:[33,31,29,28],arp:[0,2,1,2,0,1,2,1],bp:[0,.125,.375,.5,.75,.875,1.125,1.25,1.5,1.75]}}[ev.prog];
const ch=PR.ch.map(c=>c.map(m=>m+K)),root=PR.root.map(m=>m+K);
const span=(a,b,st,f,o=0)=>{for(let t=a+o;t<b-1e-6;t+=st)f(t)},bars=(p,f)=>{for(let t=p[1],i=0;t<p[2]-1e-6;t+=2,i++)f(t,i%4,Math.min(2,p[2]-t))};
const after=p=>P[P.indexOf(p)+1]?.[0],endKick=p=>['break','soft'].includes(after(p))?p[2]-.5:p[2];
for(const p of is('groove','full','drop'))span(p[1],endKick(p),.5,t=>kick(t,p[0]==='drop'?1:.95));for(const p of is('break'))span(p[1],p[2],1,t=>{kick(t,.55);kick(t+.17,.35)});for(const p of is('soft'))span(p[1],p[2],1,t=>kick(t,.6));
for(const k of kicks)for(let n=0;n<SR*.26;n++){const i=at(k)+n;if(i<N)duck[i]=Math.min(duck[i],.18+.82*(n/(SR*.26))**1.4)}
for(const p of is('groove'))span(p[1],endKick(p),1,t=>clap(t,.4),.5);for(const p of is('full','drop'))span(p[1],endKick(p),1,t=>clap(t,p[0]==='drop'?.55:.45),.5);
for(const p of P)if(after(p)==='break')for(let i=0;i<8;i++)clap(p[2]-1+i*.125,.12+.045*i);
for(const p of is('intro'))span(p[1],p[2],.125,t=>hat(t,.05+.05*(t-p[1])/2,90,Math.sin(t*9)*.5));for(const p of is('groove','full'))span(p[1],endKick(p),.5,t=>hat(t,.17,34),.25);for(const p of is('full'))span(p[1],endKick(p),.125,t=>hat(t,.07,110,-.3));
for(const p of is('drop')){span(p[1],p[2],.125,t=>hat(t,.08,100,-.2));span(p[1],p[2],.5,t=>hat(t,.2,30,-.2),.25)}for(const p of is('soft'))span(p[1],p[2],.25,t=>hat(t,.05,100,.3));for(const p of is('outro'))span(p[1],Math.min(p[2]-1,p[1]+3),.5,t=>hat(t,.07,50),.25);
for(const p of P){const k=p[0],len=p[2]-p[1];
 if(k==='intro')pad(p[1],[45+K,52+K],len+.1,.05,420);
 if(k==='break'){pad(p[1],[45,52,57,60].map(m=>m+K),len+.1,.045,620);bass(p[1],33+K,len-.4,.16)}
 if(k==='outro'){const c=ev.prog==='bright'?[48,55,60,64,67,72]:[45,52,57,60,64,69],o=Math.min(len,7);pad(p[1],c.map(m=>m+K),o,.05,1500);bass(p[1],(ev.prog==='bright'?36:33)+K,3.4,.34,.7);const q=ev.prog==='bright'?[72,76,79,84]:[69,72,76,81];span(p[1],p[1]+o-1,.5,t=>pluck(t,q[Math.round((t-p[1])*2)%4]+K,.1,0,4,2500))}
 if(k==='soft')bars(p,(t,i,l)=>{pad(t,ch[i],l+.1,.045,1100);bass(t,root[i],l-.1,.2);span(t,t+l,.25,u=>pluck(u,ch[i][PR.arp[Math.round((u-t)*4)%8]]+24,.075,(Math.round(u*4)%2?.4:-.4),6,2600))});
 if(['groove','full','drop'].includes(k)){const e=endKick(p),d=k==='drop',f=k==='full';bars(p,(t,i,l)=>{pad(t,d?ch[i].concat(ch[i][0]+12):ch[i],l+.1,d?.045:f?.034:.022,d?2200:f?1200:700);
  for(const b of PR.bp)if(b<l&&t+b<e)bass(t+b,root[i]+(b===1.75||(d&&b===.75)?12:0),PR.bp.length>8?.14:.22,d?.38:.34);
  if(PR.stab)for(const b of [0,.375,.75,1.25,1.5])if(b<l&&t+b<e)ch[i].forEach((m,j)=>pluck(t+b,m+12,d?.1:.06,(j-1)*.5,8,d?5200:2600));
  if(k!=='groove'||t-p[1]>=2||P.indexOf(p)>2){const st=d?.125:.25;span(t,Math.min(t+l,e),st,u=>{const q=Math.round((u-t)/st)%8;pluck(u,ch[i][PR.arp[q]]+(d&&q%4===3?24:12),d?.14:f?.14:.09,q%2?.45:-.45,d?10:f?9:14,d?6500:f?4200:1800)})}})}
 // transitions
 if(k==='hit')impact(p[1],1.05);if(k==='groove')impact(p[1],.55);if(k==='break')impact(p[1],.7);if(k==='drop')impact(p[1],.8);if(k==='outro')impact(p[1],.75);if(k==='soft')impact(p[1],.45);
 const nx=after(p);if(nx==='hit')noise(p[1],len,.2);if(['groove','break','drop'].includes(nx)&&k!=='intro')noise(p[2]-1,1,nx==='drop'?.3:.22);if(nx==='outro')noise(p[2]-.8,.8,.2)}
for(const w of ev.whoosh)whoosh(w,.5,.34);for(const c of ev.click){tick(c,.5,1900);tick(c+.07,.28,1400)}for(const k of ev.keys)tick(k,.38,2500+400*Math.sin(k*70));for(const[t,m]of ev.ding)ding(t,m+K);
// ── reverb: 4 combs + 2 allpass per side
function rev(inp,o){const cs=[1557,1617,1491,1422,1277].map(c=>Math.round(c*1.35)+o),bs=cs.map(c=>new Float32Array(c)),lp=cs.map(()=>0),ix=cs.map(()=>0),as=[225,556].map(c=>c+o),ab=as.map(c=>new Float32Array(c)),ai=[0,0],out=new Float32Array(N);for(let i=0;i<N;i++){let s=0;for(let k=0;k<cs.length;k++){const y=bs[k][ix[k]];lp[k]=y*.7+lp[k]*.3;bs[k][ix[k]]=inp[i]+lp[k]*.83;ix[k]=(ix[k]+1)%cs[k];s+=y}for(let k=0;k<2;k++){const b=ab[k][ai[k]],v=s;s=b-v*.5;ab[k][ai[k]]=v+b*.5;ai[k]=(ai[k]+1)%as[k]}out[i]=s*.16}return out}
const RL=rev(SL,0),RR=rev(SRr,23);
const b=Buffer.alloc(44+N*4);b.write('RIFF',0);b.writeUInt32LE(36+N*4,4);b.write('WAVEfmt ',8);b.writeUInt32LE(16,16);b.writeUInt16LE(1,20);b.writeUInt16LE(2,22);b.writeUInt32LE(SR,24);b.writeUInt32LE(SR*4,28);b.writeUInt16LE(4,32);b.writeUInt16LE(16,34);b.write('data',36);b.writeUInt32LE(N*4,40);
for(let i=0;i<N;i++){const f=Math.min(1,(N-i)/(SR*.7))*Math.min(1,i/200);const g=x=>Math.max(-1,Math.min(1,Math.tanh(x*.95)))*f*.93;b.writeInt16LE(Math.round(g(L[i]+RL[i])*32767),44+i*4);b.writeInt16LE(Math.round(g(Rr[i]+RR[i])*32767),46+i*4)}
fs.writeFileSync(process.argv[3],b);
