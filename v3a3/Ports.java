package com.xmaci.tesladroid.lab2;
import java.io.*;
import java.net.*;
final class Ports {
 static ServerSocket open() throws IOException {
  for(int port:new int[]{7777,7778,7779,0}){
   ServerSocket s=new ServerSocket();
   try{
    s.setReuseAddress(true);
    s.bind(new InetSocketAddress(port));
    return s;
   }catch(BindException busy){if(port==0)throw busy;}
   finally{if(!s.isBound())s.close();}
  }
  throw new BindException();
 }
}
