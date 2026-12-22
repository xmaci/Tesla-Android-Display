package com.xmaci.tesladroid.lab2;
import java.net.*;
class Test {
 public static void main(String[] args)throws Exception{
  for(String path:new String[]{"/ping","/ping.gif","/td.appcache","/frame"}){
   java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
   if(Probe.reply(path,out)==path.equals("/frame"))throw new AssertionError();
   String wire=out.toString("ISO-8859-1");
   if(path.equals("/frame"))continue;
   if(!wire.startsWith("HTTP/1.0 "+(path.equals("/td.appcache")?"410":"200"))||!wire.contains("Access-Control-Allow-Origin: *"))throw new AssertionError();
   if(path.equals("/ping.gif")&&!wire.contains("\r\n\r\nGIF89a"))throw new AssertionError();
  }
  for(int n=0;n<100;n++){
   try(ServerSocket a=Ports.open(); ServerSocket b=Ports.open(); ServerSocket c=Ports.open(); ServerSocket d=Ports.open()){
    if(a.getLocalPort()!=7780||b.getLocalPort()!=7781||c.getLocalPort()!=7782||d.getLocalPort()==0)throw new AssertionError();
    try(Socket client=new Socket("127.0.0.1",b.getLocalPort());Socket peer=b.accept()){peer.getOutputStream().write(42);if(client.getInputStream().read()!=42)throw new AssertionError();}
   }
  }
 }
}
