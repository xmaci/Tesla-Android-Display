const fs=require('fs'),vm=require('vm'),assert=require('assert/strict');
const s=fs.readFileSync(process.argv[2]||'web/car/app.js','utf8');
for(const mcu1 of [true,false]){
 let timers=new Map(),id=0,active=new Set(),limit=mcu1?1:3;
 const menu={style:{display:'block'}};
 const c={mcu1,$:()=>menu,setTimeout(f,t){assert.equal(t,8000);timers.set(++id,f);return id},clearTimeout(k){timers.delete(k)}};
 vm.runInNewContext(s.slice(s.indexOf('var PAGE ='),s.indexOf('function drawMenu'))+s.slice(s.indexOf('function closeSheets()'),s.indexOf('function openMenu(')),c);
 function fill(){
  menu.style.display='block';
  for(let i=0;i<18;i++) c.iconQueue.push({parentNode:{},getAttribute(){return 'img'},set src(v){active.add(this)},removeAttribute(){active.delete(this)}});
  c.pumpIcons();assert.equal(active.size,limit);
 }
 for(let i=0;i<100;i++){
  fill();const late=[...active][0].onload;
  assert.equal(timers.size,limit);
  [...timers.values()][0]();late();assert.equal(active.size,limit);
  const stale=[...active][0].onerror;
  c.resetIcons();fill();stale();assert.equal(active.size,limit);
  while(active.size){let img=[...active][0];active.delete(img);let f=i%2?img.onload:img.onerror;f();f();assert.ok(active.size<=limit)}
  assert.equal(timers.size,0);fill();c.closeSheets();assert.equal(active.size+timers.size+c.iconQueue.length,0)
 }
 console.log('PASS 100 cycles, limit',limit)
}
