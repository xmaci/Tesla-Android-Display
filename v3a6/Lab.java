package com.xmaci.tesladroid.lab2;
import android.app.*;
import android.os.*;
import android.graphics.*;
import android.media.*;
import android.hardware.display.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
public class Lab extends Activity {
 Handler ui=new Handler(Looper.getMainLooper());
 TextView status; ImageView preview; VirtualDisplay vd; Presentation panel; ImageReader reader;
 HandlerThread worker; volatile ServerSocket server,legacy; volatile byte[] jpeg;
 volatile int captured, sent, locks; volatile long last; volatile String addr=""; int drawn; 
 ThreadPoolExecutor pool;
 protected void onCreate(Bundle b){
  super.onCreate(b);
  LinearLayout box=new LinearLayout(this); box.setOrientation(1); box.setPadding(40,95,40,80);box.setBackgroundColor(0xff101923);
  TextView title=new TextView(this); title.setText("TESLADROID   /   3.0 α6"); title.setTextSize(24);title.setTextColor(0xff66ecd2);box.addView(title);
  status=new TextView(this);status.setTextSize(15);status.setTextIsSelectable(true);status.setText("MCU1 • Тест дисплея\nПідключіть Tesla до точки доступу телефона.\nЛише тестова графіка, без доступу до телефона.");box.addView(status);
  preview=new ImageView(this);box.addView(preview,new LinearLayout.LayoutParams(-1,0,1));
  go=new Button(this);go.setText("Почати тест");go.setOnClickListener(v->{
    if(reader!=null){stopLab();go.setText("Почати тест");return;}
    android.content.Intent consent=android.net.VpnService.prepare(this);
    if(consent!=null)startActivityForResult(consent,7);else begin();
  });box.addView(go);setContentView(box);
 }
 Button go;
 protected void onActivityResult(int request,int result,android.content.Intent data){
  super.onActivityResult(request,result,data);
  if(request==7){if(result==RESULT_OK)begin();else status.setText("Дозвіл VPN не надано");}
 }
 void begin(){if(server!=null)return;try{start();startForegroundService(new android.content.Intent(this,Link.class));go.setText("Завершити");}catch(Exception e){stopLab();go.setText("Повторити");status.setText(e instanceof BindException?"Не вдалося відкрити навіть резервний порт":e.toString());}}
 void start() throws Exception {
  ServerSocket socket=Ports.open();server=socket;int port=socket.getLocalPort();
  drawn=captured=sent=locks=0;last=0;addr="";
  worker=new HandlerThread("capture");worker.start();
  reader=ImageReader.newInstance(640,704,PixelFormat.RGBA_8888,3);
  reader.setOnImageAvailableListener(r->{try(Image i=r.acquireLatestImage()){
   if(i==null)return;Image.Plane p=i.getPlanes()[0];
   Bitmap raw=Bitmap.createBitmap(p.getRowStride()/4,704,Bitmap.Config.ARGB_8888);raw.copyPixelsFromBuffer(p.getBuffer());
   Bitmap bm=Bitmap.createBitmap(raw,0,0,640,704);if(raw!=bm)raw.recycle();
   ByteArrayOutputStream buf=new ByteArrayOutputStream();bm.compress(Bitmap.CompressFormat.JPEG,75,buf);
   byte[] data=buf.toByteArray();ui.post(()->{if(reader==r){jpeg=data;captured++;last=SystemClock.elapsedRealtime();preview.setImageBitmap(bm);}});
  }catch(Exception e){ui.post(()->{if(reader==r)status.setError(e.toString());});}},new Handler(worker.getLooper()));
  vd=getSystemService(DisplayManager.class).createVirtualDisplay("Lab",640,704,160,reader.getSurface(),DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION|DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
  panel=new Presentation(this,vd.getDisplay());
  View target=new View(panel.getContext()){
   Paint p=new Paint(3);
   protected void onDraw(Canvas c){
    c.drawColor(0xff102235);p.setColor(0xff6bf7d6);p.setTextSize(32);c.drawText("TESLADROID  /  MCU1",42,100,p);
    p.setTextSize(112);p.setColor(Color.WHITE);c.drawText("#"+(++drawn),40,320,p);
    p.setTextSize(30);c.drawText("VIRTUAL DISPLAY   •   ALPHA 6",40,440,p);
    p.setColor(0xff6bf7d6);c.drawRoundRect(40,535,45+drawn%60*9,557,10,10,p);
   }};
  panel.setContentView(target);panel.show();
  
  pool=new ThreadPoolExecutor(3,3,0,TimeUnit.SECONDS,new ArrayBlockingQueue<Runnable>(5));
  java.util.concurrent.atomic.AtomicIntegerArray stats=new java.util.concurrent.atomic.AtomicIntegerArray(5);
  listen(socket,socket,pool,stats);
  try{legacy=new ServerSocket(7777);listen(legacy,socket,pool,stats);}catch(IOException busy){legacy=null;}
  ServerSocket preferred=legacy==null?socket:legacy;
  int mainPort=preferred.getLocalPort();
  new Thread(()->{
   while(server==socket){
    boolean ok=Diagnostics.local(mainPort);
    Link link=Link.current;
    boolean assigned=Diagnostics.assigned();
    if(server==socket&&link!=null)link.report(assigned);
    String report="HTTP локально "+(ok?"OK":"збій")+" • 7.7.7.8 "+(assigned?"на телефоні":"не підтверджено")+"\n"+Diagnostics.hotspot(mainPort);
    if(server!=socket)return;
    addr=report;
    try{Thread.sleep(5000);}catch(InterruptedException e){return;}
   }
  }).start();
  ui.post(new Runnable(){boolean locked;public void run(){
   if(server!=socket)return;target.invalidate();
   boolean l=getSystemService(KeyguardManager.class).isKeyguardLocked();if(l&&!locked)locks++;locked=l;
   sent=stats.get(3);
   status.setText("http://7.7.7.8.sslip.io:"+mainPort+(legacy==null?"/v3":"/")+"\n"+(legacy==null?"7777 зайнятий":"Резерв • :"+port+"/v3")+" • "+Link.state+"\n"+addr+"\nTCP "+stats.get(0)+"  Health "+stats.get(4)+"  Ping "+stats.get(1)+"   HTML "+stats.get(2)+"\nJPEG "+captured+"   HTTP кадри "+sent+"\nБлокувань "+locks+" • Вік кадру "+(last==0?"—":SystemClock.elapsedRealtime()-last+" мс"));
   ui.postDelayed(this,200);
  }});
 }
 void listen(ServerSocket listener,ServerSocket owner,ThreadPoolExecutor jobs,java.util.concurrent.atomic.AtomicIntegerArray stats){
  new Thread(()->{
   while(server==owner)try{
    Socket s=listener.accept();if(!s.getInetAddress().isLoopbackAddress()){stats.incrementAndGet(0);}
    try{jobs.execute(()->Http.serve(s,"",()->server==owner,SystemClock.elapsedRealtime()-last<5000?jpeg:null,stats,()->{if(server==owner)Link.lastRemote=SystemClock.elapsedRealtime();}));}catch(RejectedExecutionException busy){s.close();}
   }catch(IOException e){if(server==owner)ui.post(()->{if(server==owner){stopLab();go.setText("Повторити");status.setText("Збій сервера • повторіть запуск");}});return;}
  }).start();
 }
 void stopLab(){

  ServerSocket s=server;server=null;if(s!=null)try{s.close();}catch(IOException ignored){}
  ServerSocket oldPort=legacy;legacy=null;if(oldPort!=null)try{oldPort.close();}catch(IOException ignored){}
  if(s!=null)stopService(new android.content.Intent(this,Link.class));
  if(pool!=null)pool.shutdownNow();if(panel!=null)panel.dismiss();if(vd!=null)vd.release();
  ImageReader old=reader;reader=null;if(old!=null){old.setOnImageAvailableListener(null,null);new Handler(worker.getLooper()).post(old::close);}
  if(worker!=null)worker.quitSafely();worker=null;vd=null;panel=null;jpeg=null;preview.setImageDrawable(null);status.setText("Тест завершено • JPEG "+captured+" / HTTP "+sent);
 }
 protected void onDestroy(){stopLab();super.onDestroy();}
}
