import time,random,sys,datetime,signal
signal.signal(signal.SIGTERM,lambda *a:sys.exit(0));random.seed(4);A=18342;t0=time.time()
def ln(l,tag,m,pid=A,tid=None):
    d=datetime.datetime.now();sys.stdout.write("%s.%03d %5d %5d %s %s: %s\n"%(d.strftime("%m-%d %H:%M:%S"),d.microsecond//1000,pid,tid or pid+7,l,tag,m));sys.stdout.flush()
ev=[(1.2,'D','Cart','cart=7F3A item added, Tide mug'),(2.2,'D','Cart','cart=7F3A item added, Rope lamp'),(3.2,'D','Cart','cart=7F3A item added, Sea towel'),(4.4,'I','Checkout','cart=7F3A opened with 3 items'),(8.6,'I','Checkout','cart=7F3A pay tapped'),(9.5,'W','SyncWorker','cart=7F3A server returned 0 items'),(9.52,'W','SyncWorker','cart=7F3A overwriting local cart'),(9.55,'W','Cart','cart=7F3A changed: 3 items to 0'),(9.8,'E','Payment','cart=7F3A nothing to charge')]
st=['FATAL EXCEPTION: main','Process: app.tidecart, PID: 18342','java.lang.IllegalStateException: cart=7F3A is empty','\tat app.tidecart.payment.PaymentService.charge(PaymentService.kt:88)','\tat app.tidecart.checkout.CheckoutViewModel.pay(CheckoutViewModel.kt:142)','\tat app.tidecart.checkout.CheckoutScreen.onPayTapped(CheckoutScreen.kt:57)','\tat android.os.Looper.loop(Looper.java:294)']
N=[('D','HttpClient',lambda:"GET /v2/catalog/%d 200"%random.randint(1,90)),('V','SensorService',lambda:"accel batch %d events"%random.randint(16,64)),('D','ImageLoader',lambda:"decoded thumb_%d.webp"%random.randint(1000,9999)),('D','WifiService',lambda:"rssi=-%d"%random.randint(41,72)),('I','Choreographer',lambda:"frame took %d ms"%random.randint(6,15))]
done=False
while True:
    t=time.time()-t0
    while ev and t>=ev[0][0]: e=ev.pop(0);ln(*e[1:])
    if t>9.9 and not done:
        done=True
        for s in st: ln('E','AndroidRuntime',s,A,A)
    l,g,f=random.choice(N);ln(l,g,f());time.sleep(random.uniform(.03,.11))
