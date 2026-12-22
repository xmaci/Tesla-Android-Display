package com.xmaci.tesladroid.lab2;
import android.app.*;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.content.Intent;
public final class Bridge extends VpnService {
 static volatile String message="VPN …";
 private ParcelFileDescriptor handle;
 @Override public int onStartCommand(Intent request,int flags,int serial){
  getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("display","Дисплей",NotificationManager.IMPORTANCE_LOW));
  startForeground(71,new Notification.Builder(this,"display").setContentTitle("TeslaDroid 3").setContentText("Локальний дисплей • 7780").setSmallIcon(android.R.drawable.ic_menu_view).build());
  try{
   if(handle==null)handle=new Builder().addAddress("7.7.7.8",32).setSession("TeslaDroid").allowFamily(2).allowFamily(10).establish();
   if(handle==null)throw new IllegalStateException();
   message="VPN увімкнено";
  }catch(Exception ex){message="VPN недоступний";stopSelf();}
  return START_NOT_STICKY;
 }
 @Override public void onDestroy(){
  if(handle!=null){try{handle.close();}catch(Exception ignored){}handle=null;message="VPN вимкнено";}
  super.onDestroy();
 }
}
