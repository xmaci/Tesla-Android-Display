package com.xmaci.tesladroid.lab2;
import android.app.*;
import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
public class Link extends VpnService {
 static volatile String state="Очікування VPN";
 ParcelFileDescriptor tun;
 public int onStartCommand(Intent i,int f,int id){
  getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("lab","TeslaDroid",2));
  startForeground(3,new Notification.Builder(this,"lab").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("TeslaDroid • тест MCU1").setContentText("Зупинити у TeslaDroid 3 Lab 2").build());
  try{
   if(tun==null)tun=new Builder().setSession("TeslaDroid Lab 2").addAddress("7.7.7.8",32).addRoute("7.7.7.8",32).allowFamily(android.system.OsConstants.AF_INET6).allowBypass().establish();
   if(tun==null)throw new IllegalStateException();
   state="VPN активний";
  }catch(Exception e){state="VPN недоступний";stopSelf();}
  return START_NOT_STICKY;
 }
 public void onDestroy(){if(tun!=null){try{tun.close();}catch(Exception ignored){}state="VPN зупинено";}super.onDestroy();}
}
