const assert=require('node:assert'),vm=require('node:vm'),fs=require('node:fs');
const js=fs.readFileSync('home.html','utf8').split('<script>')[1].split('</script>')[0];
for(let i=0;i<100;i++){
 const elements={},requests=[];
 function element(){return {style:{},children:[],appendChild(x){this.children.push(x)},removeAttribute(k){delete this[k]}}}
 const doc={getElementById:k=>elements[k]||(elements[k]=element()),createElement:element,addEventListener:(k,f)=>doc[k]=f};
 const ctx={document:doc,setTimeout:()=>1,clearTimeout(){},setInterval(){},XMLHttpRequest:function(){
  this.open=(m,p)=>this.url=p;this.setRequestHeader=(k,v)=>this.token=v;this.send=b=>{this.payload=b;requests.push(this)};
 }};
 vm.runInNewContext(js,ctx);
 function respond(url,status,text){const req=requests.shift();assert(req.url.startsWith(url));Object.assign(req,{readyState:4,status,responseText:text});req.onreadystatechange();return req;}
 doc.getElementById('code').value='111111';elements.go.onclick();respond('/pair',403,'');assert.equal(elements.pair.style.display,'block');
 elements.go.onclick();respond('/pair',200,'key');assert.equal(respond('/do',200,'["com.waze"]').token,'key');
 elements.grid.children[0].onclick();assert.equal(respond('/do',200,'OK').payload,'com.waze');
 elements.back.onclick();respond('/view',200,'stale');assert(!elements.picture.src);
 assert.equal(respond('/do',200,'OK').payload,'home');respond('/do',200,'[]');assert.equal(elements.desk.style.display,'block');
}
console.log('100 UI simulations passed');
