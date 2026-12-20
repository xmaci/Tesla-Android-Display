const vm=require('node:vm'),assert=require('node:assert/strict');
const s=require('node:fs').readFileSync('web/car/app.js','utf8');
const code=s.slice(s.indexOf('function connect()'),s.indexOf('function schedule()',s.indexOf('function connect()')));
let fails=[];
for(let mode of ['hang','ctor','open','timeout','send','success']) for(let i=0;i<100;i++){
 let timer=null,req,wait=0;
 function fail(k){if(mode===k)throw Error(k)}
 const noop=()=>{},c={tries:2,failSince:100,now:()=>30000,probing:null,retry:null,ipHost:'',host:'x',via:'',location:{host:'x'},mcu1:true,base:noop,lg:noop,hello:noop,startMj:noop,showMsg:noop,loadPanel:noop,onMessage:noop,toWaiting(){wait++},WebSocket:function(){},setTimeout(fn,n){assert.equal(n,3500);timer=fn;return 1},clearTimeout(){timer=null},XMLHttpRequest:function(){fail('ctor');req=this;this.open=()=>fail('open');this.send=()=>fail('send');Object.defineProperty(this,'timeout',{set(){fail('timeout')}});this.abort=()=>this.onerror()}};
 try{
 vm.runInNewContext(code+';connect()',c);assert(c.ws);
 if(mode==='hang'||mode==='timeout'){timer();req.onerror();assert.equal(wait,1)}
 else if(mode==='success'){let late=timer;c.ws.readyState=1;c.ws.onopen();late();assert.equal(wait,0)}
 assert(!c.probing&&!timer)
 }catch(e){fails.push(mode+':'+e.message.slice(0,30));break}
}
console.log(fails.length?fails:'600 probe watchdog scenarios PASS');process.exitCode=Number(!!fails.length)
