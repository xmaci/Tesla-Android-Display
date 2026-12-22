package com.xmaci.tesladroid.lab2;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.security.SecureRandom;
final class Gateway implements Closeable {
 interface Desk {byte[] frame();String command(String action);}
 final Desk desk;
 final String pin,token;
 final AtomicInteger connections=new AtomicInteger();
 private final ServerSocket listener;
 private final ExecutorService workers=new ThreadPoolExecutor(4,4,1,TimeUnit.SECONDS,new ArrayBlockingQueue<Runnable>(6),new ThreadPoolExecutor.AbortPolicy());
 private final Set<Socket> sockets=ConcurrentHashMap.newKeySet();
 private final ScheduledExecutorService deadlines=Executors.newSingleThreadScheduledExecutor();
 private final byte[] page;
 private String peer;
 private int attempts;
 private long retry;
 Gateway(Desk target,byte[] home,int port)throws IOException{
  desk=target;page=home;
  SecureRandom random=new SecureRandom();
  pin=String.valueOf(100000+random.nextInt(900000));
  byte[] secret=new byte[24];random.nextBytes(secret);
  token=Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
  listener=new ServerSocket();
  try{listener.setReuseAddress(true);listener.bind(new InetSocketAddress(port));}
  catch(IOException e){listener.close();throw e;}
 }
 int port(){return listener.getLocalPort();}
 void begin(){
  new Thread(()->{
   while(!listener.isClosed()){
    try{
     Socket s=listener.accept();connections.incrementAndGet();sockets.add(s);
     try{
      ScheduledFuture<?> expiry=deadlines.schedule(()->drop(s),6,TimeUnit.SECONDS);
      workers.execute(()->{try{handle(s);}catch(Exception ignored){}finally{expiry.cancel(false);drop(s);}});
     }catch(RejectedExecutionException e){drop(s);}
    }catch(IOException e){break;}
   }
  },"local-http").start();
 }
 void drop(Socket s){sockets.remove(s);try{s.close();}catch(IOException ignored){}}
 public void close(){
  try{listener.close();}catch(IOException ignored){}
  for(Socket s:sockets)drop(s);workers.shutdownNow();deadlines.shutdownNow();
 }
 synchronized boolean pair(String ip,String code){
  long now=System.nanoTime();
  if((peer!=null&&!peer.equals(ip))||retry!=0&&now-retry<0)return false;
  if(!pin.equals(code)){if(++attempts>=5){retry=now+30000000000L;attempts=0;}return false;}
  peer=ip;attempts=0;return true;
 }
 synchronized boolean valid(String ip,String credential){return ip.equals(peer)&&token.equals(credential);}
 void handle(Socket s)throws Exception{
  InetAddress remote=s.getInetAddress();
  if(!remote.isSiteLocalAddress()&&!remote.isLoopbackAddress())return;
  s.setSoTimeout(2000);
  BufferedReader stream=new BufferedReader(new InputStreamReader(s.getInputStream(),"ISO-8859-1"));
  StringBuilder header=new StringBuilder();
  while(header.length()<8192){
   int ch=stream.read();if(ch<0)return;header.append((char)ch);
   if(ch==10&&header.length()>=4&&header.substring(header.length()-4).equals("\r\n\r\n"))break;
  }
  if(header.length()>=8192)return;
  String[] rows=header.toString().split("\r\n"),first=rows[0].split(" ");
  if(first.length!=3)return;
  String host="",auth="",origin="";int size=0;
  for(String row:rows){
   int cut=row.indexOf(':');if(cut<1)continue;
   String k=row.substring(0,cut).toLowerCase(Locale.ROOT),v=row.substring(cut+1).trim();
   if(k.equals("host"))host=v;if(k.equals("origin"))origin=v;
   if(k.equals("content-length"))size=Integer.parseInt(v);
   if(k.equals("x-td"))auth=v;
  }
  if(!host.equals("7.7.7.8.sslip.io:"+port())||!origin.isEmpty()&&!origin.equals("http://"+host))return;
  String route=first[1].split("[?]",2)[0],ip=remote.getHostAddress();
  boolean get=first[0].equals("GET");
  if(get&&route.equals("/")){reply(s,200,"text/html; charset=utf-8",page);return;}
  if(get&&route.equals("/health")){text(s,200,"TD7");return;}
  if(!get&&!first[0].equals("POST"))return;
  String body="";
  if(!get){
   if(size<1||size>48)return;
   for(int i=0;i<size;i++){int c=stream.read();if(c<0)return;body+=(char)c;}
   if(route.equals("/pair")&&pair(ip,body)){text(s,200,token);return;}
  }
  if(!valid(ip,auth)){text(s,403,"Denied");return;}
  if(get&&route.equals("/view")){
   byte[] b=desk.frame();if(b==null)text(s,204,"");else text(s,200,Base64.getEncoder().encodeToString(b));return;
  }
  if(!get&&route.equals("/do")){text(s,200,desk.command(body));return;}
  text(s,404,"Missing");
 }
 static void text(Socket s,int status,String v)throws IOException{reply(s,status,"text/plain; charset=utf-8",v.getBytes("UTF-8"));}
 static void reply(Socket s,int code,String mime,byte[] b)throws IOException{
  OutputStream out=s.getOutputStream();
  String h="HTTP/1.0 "+code+" "+(code==200?"OK":code==204?"No Content":"Error")+"\r\nConnection: close\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\nContent-Type: "+mime+"\r\nContent-Length: "+b.length+"\r\n\r\n";
  out.write(h.getBytes("US-ASCII"));out.write(b);out.flush();
 }
}
