package com.xmaci.tesladroid.lab2;
import java.io.*;
import java.util.Base64;
final class Probe {
 static boolean reply(String path, OutputStream out)throws IOException {
  boolean gif=path.equals("/ping.gif"), gone=path.equals("/td.appcache");
  boolean health=path.equals("/health");
  if(!health&&!gif&&!gone&&!path.equals("/ping"))return false;
  byte[] data=gif?Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=="):
   gone?new byte[0]:(health?"TeslaDroid-V3-READY":"TeslaDroid OK").getBytes("US-ASCII");
  out.write(("HTTP/1.0 "+(gone?"410 Gone":"200 OK")+"\r\nContent-Type: "+(gif?"image/gif":"text/plain")+
    "\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nConnection: close\r\nContent-Length: "+data.length+"\r\n\r\n").getBytes("US-ASCII"));
  out.write(data);out.flush();return true;
 }
}
