const vm=require('node:vm'),assert=require('node:assert/strict');
const s=require('node:fs').readFileSync('web/car/app.js','utf8');
const code=s.slice(s.indexOf('function connect()'),s.indexOf('function schedule()',s.indexOf('function connect()')));
for(let i=0;i<100;i++){
 let waiting=0,reloads=0,req;
 const noop=()=>{},c={setTimeout:()=>1,clearTimeout:noop,tries:2,failSince:100,now:()=>30000,probing:null,retry:null,ipHost:'',host:'x',via:'',location:{host:'x',replace(){reloads++}},mcu1:true,base:noop,lg:noop,hello:noop,startMj:noop,showMsg:noop,loadPanel:noop,onMessage:noop,toWaiting(){waiting++},WebSocket:function(){},XMLHttpRequest:function(){req=this;this.open=this.send=noop;this.abort=()=>this.onerror()}};
 vm.runInNewContext(code+';connect()',c);
 const stale=req,late=stale.ontimeout,load=stale.onload;
 c.ws.readyState=1;c.ws.onopen();late();assert.equal(waiting,0);
 c.tries=2;c.failSince=150;c.connect();assert.notEqual(req,stale);
 stale.status=200;load();late();assert.equal(reloads+waiting,0);
 req.onerror();assert.equal(waiting,1);
}
console.log('100 probe cycles PASS')
