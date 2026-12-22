package com.xmaci.tesladroid.lab2;
import android.app.*;
import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
public class Link extends VpnService {
 static volatile String state="Очікування VPN";
 ParcelFileDescriptor tun,helper;
 final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper());
 boolean fallback;
 ParcelFileDescriptor open(String ip,boolean car)throws Exception{
  Builder b=new Builder().setSession(car?"TeslaDroid 3":"TeslaDroid helper").addAddress(ip,32)
     .addRoute(ip,32).setMtu(1500).allowBypass().allowFamily(android.system.OsConstants.AF_INET);
  b.allowFamily(android.system.OsConstants.AF_INET6);
  ParcelFileDescriptor fd=b.establish();
  if(fd==null)throw new IllegalStateException();
  return fd;
 }
 void closeAll(){
  if(current==this)current=null;
  handler.removeCallbacksAndMessages(null);
  for(ParcelFileDescriptor fd:new ParcelFileDescriptor[]{tun,helper})if(fd!=null)try{fd.close();}catch(Exception ignored){}
  tun=helper=null;
 }
 void single(){
  closeAll();fallback=true;
  try{tun=open(Diagnostics.CAR,true);state="VPN одинарний";}
  catch(Exception e){state="VPN недоступний";stopSelf();}
 }
 static volatile Link current;
 static volatile long lastRemote;
 int misses;
 void report(boolean assigned){
  handler.post(()->{
   if(current!=this||tun==null||fallback)return;
   if(assigned||android.os.SystemClock.elapsedRealtime()-lastRemote<15000){misses=0;return;}
   if(++misses>=2)single();
  });
 }
 public int onStartCommand(Intent i,int f,int id){
  getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("lab","TeslaDroid",2));
  startForeground(3,new Notification.Builder(this,"lab").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("TeslaDroid • тест MCU1").setContentText("Зупинити у TeslaDroid 3").build());
  if(tun==null){
   fallback=false;
   try{
    tun=open(Diagnostics.CAR,true);
    helper=open("192.168.229.230",false);
    state="VPN V2";
    current=this;
   }catch(Exception e){single();}
  }
  return START_NOT_STICKY;
 }
 public void onRevoke(){handler.post(()->{closeAll();state="VPN відкликано";stopSelf();});}
 public void onDestroy(){closeAll();if(!state.equals("VPN недоступний")&&!state.equals("VPN відкликано"))state="VPN зупинено";super.onDestroy();}
}
