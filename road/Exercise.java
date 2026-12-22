package com.xmaci.tesladroid.lab2;
import java.net.*;
import java.io.*;
import java.nio.file.*;
public class Exercise{
 static String ask(Gateway g,String path,String body,String token,int expect)throws Exception{
  try(Socket s=new Socket("127.0.0.1",g.port())){
   s.setSoTimeout(3000);
   String wire=(body.isEmpty()?"GET":"POST")+" "+path+" HTTP/1.1\r\nHost: 7.7.7.8.sslip.io:"+g.port()+"\r\nX-TD: "+token+"\r\nContent-Length: "+body.length()+"\r\n\r\n"+body;
   s.getOutputStream().write(wire.getBytes("US-ASCII"));
   String r=new String(s.getInputStream().readAllBytes(),"UTF-8");
   if(!r.startsWith("HTTP/1.0 "+expect+" "))throw new AssertionError(path);
   return r.substring(r.indexOf("\r\n\r\n")+4);
  }
 }
 public static void main(String[] args)throws Exception{
  Gateway.Desk fake=new Gateway.Desk(){public byte[] frame(){return new byte[]{1,2,3};}public String command(String k){return k;}};
  byte[] html=Files.readAllBytes(Paths.get("home.html"));
  for(int i=0;i<100;i++)try(Gateway g=new Gateway(fake,html,0)){
   g.begin();
   if(!ask(g,"/","","",200).contains("TESLADROID"))throw new AssertionError();
   ask(g,"/ping.gif","","",403);
   ask(g,"/view","","",403);ask(g,"/do","play","invalid",403);
   ask(g,"/pair","000000","",403);
   String id=ask(g,"/pair",g.pin,"",200);
   if(g.valid("192.168.0.99",id)||!ask(g,"/do","list",id,200).equals("list")||!ask(g,"/view","",""+id,200).equals("AQID"))throw new AssertionError();
  }
  System.out.println("100 clean HTTP sessions passed");
 }
}
