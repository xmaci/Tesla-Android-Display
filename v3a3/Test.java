package com.xmaci.tesladroid.lab2;
import java.net.*;
class Test {
 public static void main(String[] args)throws Exception{
  for(int n=0;n<100;n++){
   try(ServerSocket a=Ports.open(); ServerSocket b=Ports.open(); ServerSocket c=Ports.open(); ServerSocket d=Ports.open()){
    if(a.getLocalPort()!=7777||b.getLocalPort()!=7778||c.getLocalPort()!=7779||d.getLocalPort()==0)throw new AssertionError();
    try(Socket client=new Socket("127.0.0.1",b.getLocalPort());Socket peer=b.accept()){peer.getOutputStream().write(42);if(client.getInputStream().read()!=42)throw new AssertionError();}
   }
  }
 }
}
