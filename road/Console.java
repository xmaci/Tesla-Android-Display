package com.xmaci.tesladroid.lab2;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.hardware.display.*;
import android.media.*;
import android.net.VpnService;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.*;
import org.json.*;
public final class Console extends Activity {
 private final Handler main=new Handler(Looper.getMainLooper());
 private final Map<String,Intent> choices=new LinkedHashMap<>();
 private final String[] apps={"com.google.android.apps.maps","com.waze","com.spotify.music","com.google.android.apps.youtube.music","com.google.android.calculator","com.google.android.deskclock","com.iternio.abrpapp"};
 private TextView info;private Button button;
 private Gateway api;
 private ImageReader source;
 private HandlerThread encoder;
 private VirtualDisplay screen;
 private volatile byte[] photo;
 private volatile long stamp;
 private volatile int epoch;
 private volatile boolean foreground;
 private String note="";
 private KeyguardManager guard;
 private final Runnable refresh=new Runnable(){public void run(){
  if(api==null)return;
  if(locked()&&screen!=null)releaseScreen();
  info.setText("http://7.7.7.8.sslip.io:7780/\n\nКод для Tesla    "+api.pin+"\n\n"+Bridge.message+"   •   TCP "+api.connections.get()+"\n"+note);
  main.postDelayed(this,750);
 }};
 boolean locked(){return guard.isKeyguardLocked()||!getSystemService(PowerManager.class).isInteractive();}
 protected void onCreate(Bundle saved){
  super.onCreate(saved);guard=getSystemService(KeyguardManager.class);
  LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
  root.setBackgroundColor(0xff101923);root.setPadding(48,120,48,120);
  TextView name=new TextView(this);name.setText("TeslaDroid   /   3.0 α7");name.setTextColor(0xff61e2ce);name.setTextSize(26);root.addView(name);
  info=new TextView(this);info.setTextColor(Color.WHITE);info.setTextSize(18);info.setGravity(Gravity.CENTER_VERTICAL);
  info.setText("Підключіть Tesla до приватної точки доступу телефона.\n\nПісля запуску введіть код у браузері Tesla. Передача HTTP без шифрування.\n\nДля запуску програм тримайте цей екран відкритим. Блокування припиняє показ застосунку.");
  root.addView(info,new LinearLayout.LayoutParams(-1,0,1));
  button=new Button(this);button.setText("Підключити Tesla");root.addView(button);setContentView(root);
  button.setOnClickListener(v->{
   if(api!=null){end();return;}
   Intent ask=VpnService.prepare(this);
   if(ask==null)begin();else startActivityForResult(ask,90);
  });
 }
 protected void onActivityResult(int code,int result,Intent data){
  super.onActivityResult(code,result,data);
  if(code==90&&result==RESULT_OK)begin();else info.setText("Для адреси автомобіля потрібен дозвіл VPN.");
 }
 protected void onResume(){super.onResume();foreground=true;}
 protected void onPause(){foreground=false;super.onPause();}
 void begin(){
  if(api!=null)return;
  final int run=++epoch;
  try(InputStream input=getAssets().open("home.html")){
   ByteArrayOutputStream page=new ByteArrayOutputStream();byte[] block=new byte[4096];
   for(int n;(n=input.read(block))!=-1;)page.write(block,0,n);
   choices.clear();
   for(String pkg:apps){
    Intent launch=getPackageManager().getLaunchIntentForPackage(pkg);
    if(launch!=null)choices.put(pkg,launch);
   }
   api=new Gateway(new Gateway.Desk(){
    public byte[] frame(){return run==epoch&&!locked()?photo:null;}
    public String command(String action){
     FutureTask<String> job=new FutureTask<>(()->run==epoch?act(action):"Сеанс завершено");
     main.post(job);
     try{return job.get(2,TimeUnit.SECONDS);}catch(Exception ex){job.cancel(false);return "Час очікування вичерпано";}
    }
   },page.toByteArray(),7780);
   startForegroundService(new Intent(this,Bridge.class));api.begin();
   note="Відкрийте адресу в Tesla";button.setText("Завершити сеанс");refresh.run();
  }catch(Exception e){end();info.setText(e instanceof java.net.BindException?"Порт 7780 зайнятий":"Помилка запуску • "+e.getClass().getSimpleName());}
 }
 String act(String a){
  if(a.equals("home")){releaseScreen();return "OK";}
  if(locked())return "Розблокуйте телефон";
  if(a.equals("list"))return new JSONArray(choices.keySet()).toString();
  if(a.equals("play")||a.equals("prev")||a.equals("next")){
   int k=a.equals("play")?85:a.equals("prev")?88:87;
   AudioManager audio=getSystemService(AudioManager.class);
   audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,k));
   audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,k));return "OK";
  }
  if(!choices.containsKey(a))return "Застосунок недоступний";
  if(!foreground)return "Відкрийте TeslaDroid на телефоні";
  if(!getPackageManager().hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS))return "Android не підтримує другий дисплей";
  releaseScreen();
  try{
   encoder=new HandlerThread("td-jpeg");encoder.start();
   source=ImageReader.newInstance(640,704,PixelFormat.RGBA_8888,3);
   final ImageReader owner=source;
   Handler queue=new Handler(encoder.getLooper());
   owner.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener(){
    boolean scheduled;
    public void onImageAvailable(ImageReader r){
     if(scheduled)return;
     scheduled=true;
     queue.postDelayed(()->{scheduled=false;encode(r);},Math.max(0L,stamp+165-SystemClock.uptimeMillis()));
    }
   },queue);
   int mode=DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
   screen=getSystemService(DisplayManager.class).createVirtualDisplay("Road",640,704,160,owner.getSurface(),mode);
   if(screen==null)throw new IllegalStateException();
   int display=screen.getDisplay().getDisplayId();
   Intent launch=new Intent(choices.get(a)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
   if(display==0||!ActivityManager.isActivityStartAllowedOnDisplay(this,display,launch))throw new SecurityException();
   startActivity(launch,ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle());
   note="Дисплей "+display+" • запит на запуск";return "OK";
  }catch(Exception e){releaseScreen();note="Запуск відхилено • "+e.getClass().getSimpleName();return note;}
 }
 private synchronized void encode(ImageReader r){
  if(r!=source)return;
  try(Image frame=r.acquireLatestImage()){
   if(frame==null||locked())return;
   Image.Plane plane=frame.getPlanes()[0];
   int stride=plane.getRowStride(),w=frame.getWidth(),h=frame.getHeight();
   if(plane.getPixelStride()!=4)return;
   java.nio.ByteBuffer src=plane.getBuffer(),dst=java.nio.ByteBuffer.allocate(w*h*4);
   for(int y=0;y<h;y++){src.limit(y*stride+w*4);src.position(y*stride);dst.put(src);}
   dst.flip();Bitmap picture=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
   try{picture.copyPixelsFromBuffer(dst);ByteArrayOutputStream data=new ByteArrayOutputStream();
    if(picture.compress(Bitmap.CompressFormat.JPEG,73,data)){photo=data.toByteArray();stamp=SystemClock.uptimeMillis();}
   }finally{picture.recycle();}
  }catch(RuntimeException ignored){}
 }
 private synchronized void releaseScreen(){
  if(screen!=null){screen.release();screen=null;}
  if(source!=null){source.close();source=null;}
  if(encoder!=null){encoder.quitSafely();encoder=null;}
  photo=null;stamp=0;note="Лаунчер";
 }
 void end(){
  epoch++;main.removeCallbacks(refresh);releaseScreen();
  if(api!=null){api.close();api=null;stopService(new Intent(this,Bridge.class));}
  button.setText("Підключити Tesla");info.setText("Сеанс завершено");
 }
 protected void onDestroy(){end();super.onDestroy();}
}
