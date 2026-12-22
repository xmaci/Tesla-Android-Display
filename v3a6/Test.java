package com.xmaci.tesladroid.lab2;
import java.net.*;
class Test {
 public static void main(String[] args)throws Exception{
  if(!Diagnostics.ap("ap_br_wlan2")||Diagnostics.ap("rmnet_data0")||Diagnostics.ap("tun0"))throw new AssertionError();
  try(ServerSocket local=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))){
   local.setSoTimeout(3000);
   Thread test=new Thread(()->{try(Socket sock=local.accept()){
    sock.setSoTimeout(2000);
    java.io.BufferedReader r=new java.io.BufferedReader(new java.io.InputStreamReader(sock.getInputStream()));
    if("GET /health HTTP/1.0".equals(r.readLine())&&"".equals(r.readLine()))Probe.reply("/health",sock.getOutputStream());
   }catch(Exception e){throw new AssertionError(e);}});
   test.start();if(!Diagnostics.local(local.getLocalPort()))throw new AssertionError();test.join();
  }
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
