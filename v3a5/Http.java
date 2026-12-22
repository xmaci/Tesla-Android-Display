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
   String path=parts[1].split("[?]",2)[0];if(local&&!path.equals("/ping"))return;if(Probe.reply(path,s.getOutputStream())){if(!local)success.run();if(!local&&path.startsWith("/ping"))stats.incrementAndGet(1);return;}
   boolean pic=path.equals(key+"/frame");if(!pic&&!path.equals("/v3")&&!path.equals(key)&&!path.equals(key+"/"))return;
   byte[] body=pic?jpeg:("<body style='background:#102235;color:white;text-align:center;font:20px sans-serif'><img id='i' style='max-width:100%;max-height:88%'><div id='d'>Loading</div><script>var i=document.getElementById('i'),d=document.getElementById('d'),n=0,t;function next(){clearTimeout(t);t=setTimeout(next,4000);i.src='"+key+"/frame?'+Date.now()}i.onload=function(){clearTimeout(t);d.innerHTML='MCU1 / JPEG '+(++n);t=setTimeout(next,220)};i.onerror=function(){clearTimeout(t);d.innerHTML='Retry';t=setTimeout(next,1000)};next()</script>").getBytes("UTF-8");
   if(body==null)return;OutputStream out=s.getOutputStream();out.write(("HTTP/1.0 200 OK\r\nContent-Type: "+(pic?"image/jpeg":"text/html")+"\r\nCache-Control: no-store\r\nContent-Length: "+body.length+"\r\n\r\n").getBytes("US-ASCII"));out.write(body);out.flush();success.run();if(pic&&active.getAsBoolean())stats.incrementAndGet(3);else if(!pic)stats.incrementAndGet(2);
  }catch(IOException ignore){}
 }
}
