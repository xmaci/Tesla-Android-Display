(function(){
 var ports=[7777,7780,7781,7782], box=document.getElementById('box'), label=document.getElementById('d');
 var timer, watchdog, seq=0, scan=0, last=-10000, failures=0, frames=0, pending=[], moving=false, current;
 function cancel(){
  scan++;
  while(pending.length){var r=pending.pop();clearTimeout(r.timer);r.x.onreadystatechange=null;try{r.x.abort();}catch(e){}}
 }
 function check(p,id,here){
  var done=false;
  function failed(){
   if(done||scan!==id)return;
   done=true;
   if(here)for(var k=0;k<ports.length;k++)check(ports[k],id,false);
  }
  if((!here&&String(p)===location.port)||scan!==id)return;
  var base='http://'+location.hostname+':'+p, x=new XMLHttpRequest(), r={x:x};
  try{
   x.open('GET',base+'/health?t='+Date.now(),true);
   x.onreadystatechange=function(){
    if(done||x.readyState!==4||scan!==id||moving)return;
    clearTimeout(r.timer);
    if(x.status===200&&x.responseText==='TeslaDroid-V3-READY'){
     done=true;
     if(here){label.innerHTML='Server OK / JPEG retry';return;}
     moving=true;cancel();stop();location.replace(base+'/v3');
    }else failed();
   };
   pending.push(r);
   r.timer=setTimeout(function(){x.onreadystatechange=null;try{x.abort();}catch(e){}failed();},3000);
   x.send(null);
  }catch(e){failed();}
 }
 function hunt(){
  var now=Date.now(),i,id;
  if(now>=last&&now-last<10000)return;
  last=now;cancel();id=scan;
  check(location.port,id,true);
 }
 function stop(){
  seq++;clearTimeout(timer);clearTimeout(watchdog);
  if(current){current.onload=current.onerror=null;current.removeAttribute('src');current=null;}
 }
 function next(){
  if(document.hidden||moving)return;
  var id=++seq,img=new Image();current=img;
  function finish(ok){
   if(id!==seq)return;
   seq++;clearTimeout(watchdog);img.onload=img.onerror=null;current=null;
   if(ok){
    cancel();failures=0;last=-10000;
    if(box.firstChild)box.removeChild(box.firstChild);
    box.appendChild(img);label.innerHTML='MCU1 / JPEG '+(++frames);
   }else{
    img.removeAttribute('src');failures++;label.innerHTML='Reconnecting '+failures;
    if(failures>=2)hunt();
   }
   if(!moving)timer=setTimeout(next,ok?220:Math.min(3000,failures*500));
  }
  img.onload=function(){finish(true);};img.onerror=function(){finish(false);};
  watchdog=setTimeout(function(){finish(false);},4000);
  img.src='/frame?t='+Date.now()+'-'+id;
 }
 function resume(){cancel();stop();last=-10000;if(!document.hidden)next();}
 document.addEventListener('visibilitychange',resume,false);
 window.addEventListener('online',resume,false);
 window.addEventListener('pageshow',resume,false);
 next();
}());
