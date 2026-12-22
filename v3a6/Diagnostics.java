package com.xmaci.tesladroid.lab2;
import java.net.*;
import java.io.*;
import java.util.*;
final class Diagnostics {
 static final String CAR="7.7.7.8";
 // Bind only. Never send a probe to a public IP.
 static boolean assigned(){
  try(Socket s=new Socket()){
   s.bind(new InetSocketAddress(CAR,0));return true;
  }catch(Exception e){return false;}
 }
 static boolean local(int port){
  try(Socket s=new Socket()){
   s.connect(new InetSocketAddress("127.0.0.1",port),1200);
   s.setSoTimeout(1500);
   s.getOutputStream().write("GET /health HTTP/1.0\r\n\r\n".getBytes("US-ASCII"));
   BufferedReader in=new BufferedReader(new InputStreamReader(s.getInputStream(),"US-ASCII"));
   if(!"HTTP/1.0 200 OK".equals(in.readLine()))return false;
   for(int n=0;n<16;n++){
    String line=in.readLine();if(line==null)return false;
    if(line.isEmpty())return "TeslaDroid-V3-READY".equals(in.readLine());
   }
  }catch(Exception ignored){}
  return false;
 }
 static boolean ap(String name){
  return name.matches("(ap[0-9]+|ap_br_.*|softap.*|swlan.*|wlan[1-9][0-9]*)");
 }
 static String hotspot(int port){
  try{
   for(NetworkInterface n:Collections.list(NetworkInterface.getNetworkInterfaces())){
    if(!ap(n.getName())||!n.isUp())continue;
    for(InetAddress a:Collections.list(n.getInetAddresses()))
     if(a instanceof Inet4Address && a.isSiteLocalAddress())
      return "Можлива точка • http://"+a.getHostAddress()+":"+port+"/v3";
   }
  }catch(Exception ignored){}
  return "IP точки не видно";
 }
}
