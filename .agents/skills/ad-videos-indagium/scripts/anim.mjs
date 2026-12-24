// anim.mjs <jpg folder> <out.webp> <fps> <quality> [tolerance]: animated WebP without ghosts. img2webp keeps pixels that changed only a little, which leaves pale traces after a fade; here the whole changed rectangle is replaced.
import {spawnSync,spawn} from 'child_process';import fs from 'fs';import os from 'os';
const [dir,out,fps,q,tol=0]=process.argv.slice(2),L=fs.readdirSync(dir).filter(f=>f.endsWith('.jpg')).sort();
const [w,h]=spawnSync('ffprobe',['-v','error','-show_entries','stream=width,height','-of','csv=p=0',dir+'/'+L[0]]).stdout.toString().trim().split(',').map(Number),N=w*h*3,tmp=fs.mkdtempSync(dir+'/anim-');
const ff=spawn('ffmpeg',['-nostdin','-v','error','-f','image2','-pattern_type','glob','-i',dir+'/*.jpg','-f','rawvideo','-pix_fmt','rgb24','-'],{stdio:['ignore','pipe','inherit']});
const F=[];let ref=null,buf=[],len=0,i=0;const at=k=>Math.round(k*1000/fps);
// changed rectangle against what is on screen; tolerance >0 only for frames that come from a compressed video, checked on 8x8 averages
function box(a,b){let x0=w,y0=h,x1=-1,y1=-1;const T=+tol;
 if(!T){for(let y=0;y<h;y++){const o=y*w*3;if(!a.compare(b,o,o+w*3,o,o+w*3))continue;if(y0>y)y0=y;y1=y;let x=0;while(x<x0*3&&a[o+x]===b[o+x])x++;x0=Math.min(x0,x/3|0);x=w*3-1;while(x>x1*3+2&&a[o+x]===b[o+x])x--;x1=Math.max(x1,x/3|0)}}
 else for(let y=0;y+8<=h;y+=8)for(let x=0;x+8<=w;x+=8){let s=0,m=0;for(let j=0;j<8;j++)for(let k=0;k<8;k++){const p=((y+j)*w+x+k)*3+1,d=a[p]-b[p];s+=d;m+=Math.abs(d)}if(Math.abs(s)>T*64*.35||m>T*64){x0=Math.min(x0,x);y0=Math.min(y0,y);x1=Math.max(x1,x+7);y1=Math.max(y1,y+7)}}
 return x1<0?null:[x0&~1,y0&~1,x1,y1]}
function frame(b){const t=i++;let r=ref?box(b,ref):[0,0,w-1,h-1];if(!r)return;const [x0,y0,x1,y1]=r,W=x1-x0+1,H=y1-y0+1,o=Buffer.alloc(W*H*3);ref=ref||Buffer.alloc(N);
 for(let y=0;y<H;y++){const s=((y0+y)*w+x0)*3;b.copy(o,y*W*3,s,s+W*3);b.copy(ref,s,s,s+W*3)}const f=`${tmp}/${F.length}`;fs.writeFileSync(f+'.ppm',Buffer.concat([Buffer.from(`P6\n${W} ${H}\n255\n`),o]));F.push({f,x0,y0,t})}
for await(const c of ff.stdout){buf.push(c);len+=c.length;while(len>=N){const a=Buffer.concat(buf);frame(a.subarray(0,N));buf=[a.subarray(N)];len-=N}}
let k=0;await Promise.all(Array.from({length:Math.max(2,os.cpus().length-2)},async()=>{while(k<F.length){const f=F[k++].f;await new Promise((r,j)=>spawn('cwebp',['-quiet','-q',q,'-m','6','-sharp_yuv',f+'.ppm','-o',f+'.webp']).on('exit',c=>c?j(new Error('cwebp')):r()))}}));
const a=[];F.forEach((f,n)=>a.push('-frame',f.f+'.webp',`+${at(n+1<F.length?F[n+1].t:i)-at(f.t)}+${f.x0}+${f.y0}+0-b`));const r=spawnSync('webpmux',[...a,'-loop','0','-o',out]);if(r.status)throw new Error(r.stderr.toString());fs.rmSync(tmp,{recursive:true});console.log(`${i} frames, ${F.length} kept, ${fs.statSync(out).size/1024|0} KB`);
