// gendoc.mjs: invented data for the user guide's clips, made from shop.log (run genlog.mjs first): a run that works, the shop app's source, an obfuscated crash with its mapping file.
import fs from 'fs';
const z=(n,w=2)=>String(n).padStart(w,'0'),src=fs.readFileSync('data/shop.log','utf8').trimEnd().split('\n');
// 1. shop-ok.log: another run with the same test cart, 3 h 17 min earlier; the server answers with all three items and the payment goes through
const back=(3*3600+17*60+22)*1000+417,ts=(l,add=0)=>{const m=l.match(/^(\d\d-\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3})/);if(!m)return l;let t=((+m[2]*60+ +m[3])*60+ +m[4])*1000+ +m[5]-back+add;return`${m[1]} ${z(Math.floor(t/3600000))}:${z(Math.floor(t/60000)%60)}:${z(Math.floor(t/1000)%60)}.${z(t%1000,3)}${l.slice(18)}`};
const ok=[];src.forEach((l,i)=>{if(/ AndroidRuntime: /.test(l)||/cart=7F3A (overwriting|changed)/.test(l))return;l=l.replace('W SyncWorker: cart=7F3A server returned 0 items','I SyncWorker: cart=7F3A server returned 3 items').replace('E Payment: cart=7F3A nothing to charge','I Payment: cart=7F3A charged 3 items, 84.90 EUR');ok.push(ts(l));if(/charged 3 items/.test(l))ok.push(ts(l.replace(/18360 I Payment.*/,'18342 I Checkout: cart=7F3A order 5512 confirmed'),6))});
fs.writeFileSync('data/shop-ok.log',ok.filter((_,i)=>i%19!==7||/7F3A/.test(ok[i])).join('\n')+'\n');
// 2. the shop app's source: PaymentService.charge ends at line 88, like the stack trace says
const dir='data/tidecart-app/src/main/java/app/tidecart';fs.mkdirSync(dir+'/payment',{recursive:true});fs.mkdirSync(dir+'/cart',{recursive:true});
const body=`    /** Charges everything in the cart and returns the receipt. */
    fun charge(cart: Cart): Receipt {
        Log.i(TAG, "cart=\${cart.id} reading items")
        val items = cart.items()
        if (items.isEmpty()) {
            Log.e(TAG, "cart=\${cart.id} nothing to charge")
            throw IllegalStateException("cart=\${cart.id} is empty")
        }
        val total = items.sumOf { it.price }
        val receipt = try {
            gateway.charge(cart.id, total)
        } catch (e: IOException) {
            // The bank may have the money already, so ask before a second try.
            Log.w(TAG, "cart=\${cart.id} no answer, checking")
            gateway.find(cart.id) ?: gateway.charge(cart.id, total)
        }
        Log.i(TAG, "cart=\${cart.id} charged \${items.size} items")
        orders.save(receipt)
        cart.clear()
        return receipt
    }
}
`.split('\n');
const head=`package app.tidecart.payment

import android.util.Log
import app.tidecart.cart.Cart
import java.io.IOException

private const val TAG = "Payment"

data class Receipt(val cartId: String, val total: Double)

interface Gateway {
    fun charge(cartId: String, total: Double): Receipt
    fun refund(cartId: String): Receipt
}

/** Talks to the payment gateway. */
class PaymentService(private val gateway: Gateway) {
`.split('\n'),fill=[];const at=body.findIndex(l=>l.includes('throw'))+1,need=88-at-(head.length-1);
const f=['','    /** Returns the money of an earlier charge. */','    fun refund(cartId: String): Receipt {','        Log.i(TAG, "cart=$cartId refund started")','        val receipt = gateway.refund(cartId)','        Log.i(TAG, "cart=$cartId refunded ${receipt.total} EUR")','        return receipt','    }','','    /** Checks a card before the customer pays. */','    fun check(card: String): Boolean {','        val digits = card.filter { it.isDigit() }','        Log.d(TAG, "card check, ${digits.length} digits")','        return digits.length in 13..19','    }',''];
while(fill.length<need-f.length)fill.push(fill.length===0?'':`    private val step${fill.length} = "payment step ${fill.length}"`);fill.push(...f);fs.writeFileSync(dir+'/payment/PaymentService.kt',[...head.slice(0,-1),...fill.slice(0,need),...body].join('\n'));
fs.writeFileSync(dir+'/cart/Cart.kt','package app.tidecart.cart\n\nimport android.util.Log\n\nprivate const val TAG = "Cart"\n\ndata class Item(val sku: Int, val price: Double)\n\nclass Cart(val id: String) {\n    private val items = mutableListOf<Item>()\n\n    fun items(): List<Item> = items\n\n    fun add(item: Item) {\n        items += item\n        Log.d(TAG, "cart=$id item added, sku ${item.sku}")\n    }\n}\n');
// 3. release.log + mapping.txt: the same crash from a release build
fs.writeFileSync('data/release.log',src.slice(170900,171296).concat(['FATAL EXCEPTION: main','Process: app.tidecart, PID: 18342','java.lang.IllegalStateException: cart=7F3A is empty','\tat c4.a.b(SourceFile:88)','\tat d1.k.a(SourceFile:142)','\tat d1.f.c(SourceFile:57)','\tat android.view.View.performClick(View.java:7659)','\tat android.os.Handler.handleCallback(Handler.java:958)','\tat android.os.Looper.loop(Looper.java:294)'].map(x=>'06-18 14:21:45.204 18342 18342 E AndroidRuntime: '+x),src.slice(171312,171600)).join('\n')+'\n');
fs.writeFileSync('data/mapping.txt','app.tidecart.payment.PaymentService -> c4.a:\n    1:200:app.tidecart.payment.Receipt charge(app.tidecart.cart.Cart):1:200 -> b\napp.tidecart.checkout.CheckoutViewModel -> d1.k:\n    1:300:void pay():1:300 -> a\napp.tidecart.checkout.CheckoutScreen -> d1.f:\n    1:200:void onPayTapped():1:200 -> c\n');
console.log('shop-ok',ok.length,'line 88:',fs.readFileSync(dir+'/payment/PaymentService.kt','utf8').split('\n')[87]);
// 4. app.log + system.log (one phone, two logs: the Wi-Fi drops 212 ms before the payment fails), kiosk.csv (a format the app does not know), slow.log (a cart that takes 2.4 s to open)
{let seed=41;const R=()=>{seed=(seed*1664525+1013904223)>>>0;return seed/4294967296},ri=(a,b)=>a+Math.floor(R()*(b-a+1)),pk=a=>a[ri(0,a.length-1)];
const hms=t=>`${z(Math.floor(t/3600000))}:${z(Math.floor(t/60000)%60)}:${z(Math.floor(t/1000)%60)}.${z(t%1000,3)}`,L=(t,pid,tid,l,tag,m)=>`06-18 ${hms(t)} ${String(pid).padStart(5)} ${String(tid).padStart(5)} ${l} ${tag}: ${m}`;
const APPN=[['D','HttpClient',()=>`<-- 200 /v2/catalog/page/${ri(1,90)} (${ri(20,280)} ms)`],['D','ImageLoader',()=>`decoded thumb_${ri(1000,9999)}.webp in ${ri(1,14)} ms`],['V','Recycler',()=>`bind position=${ri(0,400)}`],['D','Analytics',()=>`queued event scroll_depth=${ri(5,100)}`],['I','Cart',()=>`total updated, ${ri(1,4)} items`]];
const SYSN=[['D','WifiService',1489,()=>`rssi=-${ri(41,72)} linkSpeed=${ri(200,866)}`],['D','AudioFlinger',701,()=>`mixer standby after ${ri(100,3000)} ms`],['V','WindowManager',1489,()=>`Relayout Window viewVisibility=0`],['D','BatteryStats',1489,()=>`level=${ri(61,63)} temp=${ri(280,310)}`],['I','PowerManager',1489,()=>`Acquired wakelock tag=job:${ri(1000,9999)}`],['V','SensorService',1489,()=>`accel batch ${ri(16,64)} events`]];
const T=(10*3600+12*60+45)*1000+980;
const run=(from,to,gap,f,keys)=>{const o=[];let t=from;while(t<to){if(!keys.some(k=>Math.abs(k[0]-t)<gap[2]))o.push([t,f(t)]);t+=ri(gap[0],gap[1])}keys.forEach(k=>o.push([k[0],k[1]]));return o.sort((a,b)=>a[0]-b[0]).map(x=>x[1])};
const an=t=>{const[l,g,f]=pk(APPN);return L(t,20417,20417+ri(3,40),l,g,f())},sn=t=>{const[l,g,p,f]=pk(SYSN);return L(t,p,p+ri(3,60),l,g,f())};
const ak=[[T-420,'I','Checkout','pay pressed, 3 items'],[T-377,'D','HttpClient','--> POST /v2/pay'],[T,'E','HttpClient','POST /v2/pay failed: connection reset'],[T+14,'W','Checkout','payment failed, showing the retry screen']].map(k=>[k[0],L(k[0],20417,20417,k[1],k[2],k[3])]);
const sk=[[T-338,'W','WifiService','rssi=-88, signal is very weak'],[T-212,'W','ConnectivityService','Wi-Fi lost, switching to mobile data'],[T-61,'I','ConnectivityService','mobile data is the default network']].map(k=>[k[0],L(k[0],1489,1522,k[1],k[2],k[3])]);
const a=run(T-240000,T+60000,[60,260,60],an,ak),s=run(T-240000,T+60000,[40,170,45],sn,sk);fs.writeFileSync('data/app.log',a.join('\n')+'\n');fs.writeFileSync('data/system.log',s.join('\n')+'\n');
// a table: time, level, component, message, duration_ms
const C=[['INFO','scanner','barcode read',2,19],['INFO','cart','item added',1,8],['INFO','printer','receipt printed',380,920],['DEBUG','screen','page changed',4,30],['INFO','payment','card accepted',900,1900],['WARN','printer','paper is low',1,3]],rows=[];let t=9*3600000+4*60000+11200;
for(let i=0;i<2400;i++){t+=i===2371?8204:i===2372?14:ri(120,5200);const c=i===2371?['ERROR','payment','card reader did not answer',8000,8000]:i===2372?['ERROR','payment','sale cancelled',12,12]:pk(C);rows.push(`2026-06-18T${hms(t)}Z,${c[0]},${c[1]},${c[2]},${ri(c[3],c[4])}`)}
fs.writeFileSync('data/kiosk.csv','time,level,component,message,duration_ms\n'+rows.join('\n')+'\n');
// slow.log: opening the cart waits 2,412 ms for a lock that a database clean-up holds
const Q=(14*3600+31*60+8)*1000+204,k=[[Q,M(),'I','Cart','cart button pressed'],[Q+6,M(),'D','Cart','opening the cart'],[Q+11,M(),'D','Cart','loading 3 items'],[Q+2423,M(),'I','Cart','items loaded'],[Q+2431,M(),'D','Cart','cart shown'],[Q+2440,M(),'I','Choreographer','Skipped 144 frames! The application may be doing too much work on its main thread.'],
 [Q+2,20466,'I','Database','clean-up started'],[Q+2409,20466,'I','Database','clean-up finished, 18,204 rows removed'],[Q+2419,M(),'W','art','Long monitor contention with owner db-clean-up (20466) at app.tidecart.db.Store.vacuum() for 2.408s']].map(x=>[x[0],L(x[0],20417,x[1],x[2],x[3],x[4])]);function M(){return 20417}
const quiet=t=>t>Q-90&&t<Q+2500,f1=run(Q-60000,Q+20000,[90,340,1],t=>quiet(t)?null:an(t),k).filter(Boolean),f2=run(Q-60000,Q+20000,[25,120,1],sn,[[Q-59000,L(Q-59000,1489,1522,'I','ActivityManager','Start proc 20417:app.tidecart/u0a282 for next-top-activity {app.tidecart/.MainActivity}')]]);
fs.writeFileSync('data/slow.log',[...f1,...f2].sort((x,y)=>x.slice(6,18)<y.slice(6,18)?-1:1).join('\n')+'\n');console.log('app',a.length,'system',s.length,'kiosk',rows.length,'slow',f1.length+f2.length)}
