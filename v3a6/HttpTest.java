package com.xmaci.tesladroid.lab2;
import java.net.*;
import java.io.*;
import java.util.concurrent.atomic.AtomicIntegerArray;
class HttpTest {
 static class Client extends Socket {
  ByteArrayOutputStream out=new ByteArrayOutputStream();
  String path;
  Client(String p){path=p;}
  public InetAddress getInetAddress(){try{return InetAddress.getByName("192.168.43.5");}catch(Exception e){throw new AssertionError();}}
  public void setSoTimeout(int t){}
  public InputStream getInputStream(){return new ByteArrayInputStream(("GET "+path+" HTTP/1.1\r\nHost: 7.7.7.8.sslip.io:7777\r\n\r\n").getBytes());}
  public OutputStream getOutputStream(){return out;}
 }
 public static void main(String[] args)throws Exception{
  AtomicIntegerArray counts=new AtomicIntegerArray(5);
  for(int i=0;i<100;i++){
   for(String path:new String[]{"/health?t=1","/ping.gif?123","/","/v3","/frame?123"}){
    Client c=new Client(path);
    Http.serve(c,"",()->true,new byte[]{-1,-40,-1,-39},counts,()->{});
    String response=c.out.toString("ISO-8859-1");
    if(!response.startsWith("HTTP/1.0 200 OK")||!response.contains(path.startsWith("/health")?"TeslaDroid-V3-READY":path.startsWith("/ping")?"GIF89a":path.startsWith("/frame")?"image/jpeg":"MCU1 / JPEG"))throw new AssertionError(path);
   }
  }
  if(counts.get(4)!=100||counts.get(1)!=100||counts.get(2)!=200||counts.get(3)!=100)throw new AssertionError();
 }
}
