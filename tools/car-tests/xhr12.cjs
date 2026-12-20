const assert=require('node:assert/strict'),vm=require('node:vm'),fs=require('node:fs');
const src=fs.readFileSync(process.argv[2]||'web/car/app.js','utf8');
const requests=[], timers=new Map();
let id=0;
const env={base:()=>'',panelText:'',panel:null,allApps:null,drawDock(){},drawMenu(){},closeSheets(){},PAGE:18,$:()=>({style:{display:'block'}}),
setTimeout(fn,ms){assert.equal(ms,8000);timers.set(++id,fn);return id},clearTimeout(i){timers.delete(i)},
XMLHttpRequest:class{
 constructor(){requests.push(this)}
 open(method,url){this.url=url}
 send(){if(env.error)throw Error()}
 abort(){this.aborted=true;if(this.onabort)this.onabort()}
 reply(raw,status=200){this.status=status;this.responseText=raw;this.onload()}
}};
vm.runInNewContext(src.slice(src.includes('var pendingJson')?src.indexOf('var pendingJson'):src.indexOf('function loadPanel()'),src.indexOf('function appBtn('))+src.slice(src.indexOf('function openMenu('),src.indexOf('// App menu with icons')),env);
for(let i=0;i<100;i++){
 env.allApps=null;const n=requests.length;
 env.openMenu(false);env.openMenu(false);env.loadPanel();env.loadPanel();
 assert.equal(requests.length-n,2);
 const [apps,panel]=requests.slice(n);
 [...timers.values()].forEach(f=>f());
 assert.ok(apps.aborted&&panel.aborted);
 assert.equal(requests.length-n,3);
 requests[n+2].reply(JSON.stringify({fav:[],rec:[],i}));
 panel.reply('{"fav":[],"rec":[],"i":-1}');
 assert.equal(env.panel.i,i);
 env.openMenu(false);apps.reply('["old"]');
 assert.equal(env.allApps,null);
 requests.at(-1).reply('bad');assert.ok(env.appsFailed);
 env.openMenu(false);requests.at(-1).reply('[]',503);assert.ok(env.appsFailed);
 env.error=true;env.openMenu(false);env.error=false;
 env.openMenu(false);requests.at(-1).reply('[]');assert.equal(env.allApps.length,0);
 assert.equal(timers.size,0);
}
console.log('100 offline XHR cycles PASS')
