package com.xmaci.tesladroid.lab2;
import java.net.*;
import java.io.*;
final class Http {
 static void serve(Socket s,String key,java.util.function.BooleanSupplier active,byte[] jpeg,java.util.concurrent.atomic.AtomicIntegerArray stats,Runnable success){
  try(Socket client=s){
   client.setSoTimeout(2000);boolean local=client.getInetAddress().isLoopbackAddress();if(!local&&!client.getInetAddress().isSiteLocalAddress())return;
   InputStream in=s.getInputStream();StringBuilder h=new StringBuilder();
   while(h.length()<4096){int x=in.read();if(x<0)return;h.append((char)x);if(x==10&&h.toString().endsWith("\r\n\r\n"))break;}
   String[] parts=h.toString().split(" ",3);if(parts.length<3||!parts[0].equals("GET")||!active.getAsBoolean())return;
   String path=parts[1].split("[?]",2)[0];if(local&&!path.equals("/ping")&&!path.equals("/health"))return;if(!local&&path.equals("/health")&&jpeg==null)return;if(Probe.reply(path,s.getOutputStream())){if(!local&&path.equals("/health"))stats.incrementAndGet(4);else if(!local)success.run();if(!local&&path.startsWith("/ping"))stats.incrementAndGet(1);return;}
   boolean pic=path.equals(key+"/frame");if(!pic&&!path.equals("/v3")&&!path.equals(key)&&!path.equals(key+"/"))return;
   byte[] body=pic?jpeg:Page.HTML;
   if(body==null)return;OutputStream out=s.getOutputStream();out.write(("HTTP/1.0 200 OK\r\nContent-Type: "+(pic?"image/jpeg":"text/html")+"\r\nCache-Control: no-store\r\nContent-Length: "+body.length+"\r\n\r\n").getBytes("US-ASCII"));out.write(body);out.flush();success.run();if(pic&&active.getAsBoolean())stats.incrementAndGet(3);else if(!pic)stats.incrementAndGet(2);
  }catch(IOException ignore){}
 }
}
