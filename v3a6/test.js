const assert=require('assert'),fs=require('fs'),vm=require('vm');
const js=fs.readFileSync('client.js','utf8');
assert(fs.readFileSync('Page.java','utf8').includes(JSON.stringify(js).slice(1,-1)));
for(let i=0;i<100;i++){
 let images=[],requests=[],moves=[],handlers={},timers=new Map(),id=0,now=50000,box={appendChild(x){this.firstChild=x},removeChild(){this.firstChild=null}};
 const doc={getElementById:k=>k==='box'?box:{},addEventListener:(k,f)=>handlers[k]=f};
 const ctx={window:doc,document:doc,Date:{now:()=>now},location:{hostname:'7.7.7.8.sslip.io',port:'7777',replace:u=>moves.push(u)},
 setTimeout:(f,t)=>{timers.set(++id,{f,t});return id},clearTimeout:k=>timers.delete(k),
 Image:function(){images.push(this);this.removeAttribute=()=>{}},
 XMLHttpRequest:function(){requests.push(this);this.open=(m,u)=>this.url=u;this.send=()=>{};this.abort=()=>this.aborted=true}};
 function tick(t){let entry=[...timers].find(([k,v])=>v.t===t);assert(entry);timers.delete(entry[0]);now+=t;entry[1].f()}
 function reply(x,msg){Object.assign(x,{readyState:4,status:200,responseText:msg});x.onreadystatechange()}
 vm.runInNewContext(js,ctx);
 let stale=images.at(-1).onload;
 tick(4000);stale();tick(500);images.at(-1).onerror();assert.equal(requests.length,1);
 if(i%5===0){
  reply(requests[0],'TeslaDroid-V3-READY');assert.equal(requests.length,1);assert.equal(moves.length,0);continue;
 }
 if(i%3===0)tick(3000);else reply(requests[0],'unavailable');
 requests.shift();assert.equal(requests.length,3);
 reply(requests[0],'wrong');assert.equal(moves.length,0);
 if(i%2){
  reply(requests[1],'TeslaDroid-V3-READY');assert.deepEqual(moves,['http://7.7.7.8.sslip.io:7781/v3']);assert.equal(timers.size,0);
 }else{
  tick(3000);assert(requests[1].aborted);
  tick(1000);images.at(-1).onerror();assert.equal(requests.length,3);
  doc.hidden=true;handlers.visibilitychange();assert.equal(timers.size,0);
  doc.hidden=false;handlers.visibilitychange();images.at(-1).onload();assert(box.firstChild);assert.equal(moves.length,0);
 }
}
console.log('100 browser simulations passed')
