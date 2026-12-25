/* Host-side scanner checks. Requires Playwright + Chromium; fully synthetic pages. */
const {chromium}=require('playwright');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const scanner=fs.readFileSync(path.join(__dirname,'../app/src/main/res/raw/scan_chapter.js'),'utf8');
const base='https://reader.example/chapter?page=1';
const page2='https://reader.example/chapter?page=2';
const image='https://reader.example/p1.png';
const cases=[
  {name:'explicit next page',links:'<a class="next-page" href="?page=2">Далее</a>',expected:page2},
  {name:'skip earlier next chapter and keep page link',links:'<a rel="next" href="/chapter2">Следующая глава</a><a class="next-page" href="?page=2">Следующая страница</a>',expected:page2},
  {name:'skip earlier foreign next link and keep local page',links:'<a rel="next" href="https://other.example/next">Next</a><a class="next-page" href="?page=2">Next page</a>',expected:page2},
  {name:'skip fragment-only link and keep real next page',links:'<a rel="next" href="#next">Далее</a><a class="next-page" href="?page=2">Следующая страница</a>',expected:page2},
  {name:'no following a chapter instead of page',links:'<a rel="next" href="/chapter2">Следующая глава</a>',expected:''},
  {name:'plain text page link fallback',links:'<a href="?page=2">Вперёд</a>',expected:page2},
  {name:'invalid scheme followed by valid page',links:'<a rel="next" href="http://reader.example/next">Next</a><a href="?page=2">Next page</a>',expected:page2},
  {name:'chapter link at same origin must not be used',links:'<a class="next-page" href="/volume2" title="Next chapter">Next</a>',expected:''},
  {name:'self URL with different fragment must not be followed',links:'<a rel="next" href="?page=1#bottom">Next</a>',expected:''},
  {name:'ARIA chapter description is ignored',links:'<a rel="next" href="/chapter2" aria-label="Next chapter">→</a><a href="?page=2">Next page</a>',expected:page2},
  {name:'strip fragment from real next page URL',links:'<a href="?page=2#top">Next page</a>',expected:page2},
  {name:'DOM reader images keep order, ignore decoration, prefer lazy source',links:'',body:'<header><img width="900" height="900" src="/logo.png"></header><div id="reader"><img width="300" height="400" data-src="/10.png" src="/placeholder.png"><img width="300" height="400" src="/2.png"><img width="300" height="400" src="/1.png"></div>',expected:'',images:['https://reader.example/10.png','https://reader.example/2.png','https://reader.example/1.png']},
  {name:'ReadManga indexed tuple order and CDN-only query removal',url:'https://readmanga.me/demo/vol1/1',links:'',body:'<script type="application/json">rm_h.readerInit([["rm.one-way.work","https://","/10.png?bad=1"],["cdn.example","https://","/2.png?token=fixture"]]);</script>',expected:'',images:['https://rm.one-way.work/10.png','https://cdn.example/2.png?token=fixture'],indexed:true},
  {name:'more than 500 marked pages rejected',links:'',body:'<div id="reader">'+Array.from({length:501},(_,i)=>'<img width="300" height="400" src="/'+i+'.png">').join('')+'</div>',error:'limit'}
];
(async()=>{const browser=await chromium.launch(process.env.CHROMIUM_PATH?{executablePath:process.env.CHROMIUM_PATH}:{});let failed=0;
 try{for(const t of cases){const ctx=await browser.newContext({serviceWorkers:'block'});const p=await ctx.newPage();try{
   await ctx.route('**/*',r=>r.request().isNavigationRequest()?r.fulfill({contentType:'text/html; charset=utf-8',body:'<!doctype html><meta charset=utf-8><title>Fixture</title>'+(t.body??'<div id="reader"><img width="300" height="400" src="/p1.png"></div>')+t.links}):r.abort());
   await p.goto(t.url??base);
   const v=await p.evaluate(scanner+'(false)');
   if(t.error){assert.equal(v.error,t.error)}else{assert.deepEqual(v.images,t.images??[image]);assert.equal(v.next,t.expected);if(t.indexed)assert.equal(v.indexed,true)}console.log('PASS',t.name);
 }catch(e){++failed;console.log('FAIL',t.name,JSON.stringify(e.actual),JSON.stringify(e.expected),e.message);}finally{await ctx.close()}}}
 finally{await browser.close()}console.log('Failures',failed,'of',cases.length);process.exitCode=failed?1:0;
})().catch(e=>{console.error(e);process.exit(1)});
