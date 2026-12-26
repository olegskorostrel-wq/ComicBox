package com.comicbox.app.translation
import java.nio.file.Files
private fun key(i:Int, book:String="book", fingerprint:String="f$i", target:String="ru", version:String="v1")=
 TranslationPageKey(book,i,fingerprint,target,"ocr1",version,"layout1")
private fun result(text:String="Перевод")=PageTranslation.validated(listOf(TextRegion("a",RegionKind.DIALOGUE,"Text")),listOf("a" to text))
private fun expectFailure(block:()->Unit) { check(runCatching(block).isFailure) }
private fun <T> eq(a:T,b:T){check(a==b){"expected $b got $a"}}
fun main(){
 val root=Files.createTempDirectory("comicbox-kt-check")
 try {
 val pages=(0..404).map{key(it)}
 val cache=DiskTranslationCache(root)
 val q=ReadAheadQueue(cache)
 val checks=linkedMapOf<String,()->Unit>(
 "current first and bounded" to {
 q.move(pages,0,6.0,1.0,5)
 eq(q.pending().first(),pages[0]);check(q.pending().size<=10);check(pages.last() !in q.pending())
 },
 "batch waits for enough pages unless tail" to {
 q.move(pages,0,6.0,1.0,1)
 eq(q.take(5),null)
 q.move(pages,403,6.0,1.0,5)
 val b=q.take(5)!!
 eq(b.keys.first(),pages[403]);check(b.keys.size<=3)
 q.fail(b)
 },
 "jump and late completion preserve stable identity" to {
 q.move(pages,0,6.0,1.0,5)
 val b=q.take(5)!!
 q.move(pages,300,6.0,1.0,5)
 eq(q.pending().first(),pages[300]);check(pages[1] !in q.pending())
 eq(q.take(5),null)
 q.complete(b,b.keys.associateWith{result()})
 eq(cache.get(pages[0]),result());eq(cache.get(pages[300]),null)
 },
 "wrong ticket cannot poison" to {
 q.move(pages,300,6.0,1.0,5)
 val old=q.take(5)!!;q.fail(old)
 val newer=q.take(5)!!
 expectFailure{q.complete(old,old.keys.associateWith{result()})}
 eq(cache.get(pages[300]),null)
 q.fail(newer)
 },
 "partial batch rejected before write" to {
 val b=q.take(5)!!
 expectFailure{q.complete(b,mapOf(b.keys.first() to result()))}
 eq(cache.get(b.keys.first()),null);q.fail(b)
 },
 "reorder and hide stable keys cache" to {
 val order=listOf(pages[0],pages[7],pages[9],pages[405-1])
 q.move(order,0,6.0,1.0,5)
 eq(q.pending().first(),pages[7])
 q.move(listOf(pages[8])+order+key(405),0,6.0,1.0,5)
 eq(q.pending().first(),pages[8])
 },
 "restart and stale fingerprints" to {
 eq(DiskTranslationCache(root).get(pages[0]),result())
 for(k in listOf(key(0,"other"),key(0,fingerprint="changed"),key(0,target="en"),key(0,version="v2")))eq(cache.get(k),null)
 },
 "corrupted cache rejected" to {
 cache.put(key(202),result());Files.write(cache.path(key(202)),byteArrayOf(1,2,3))
 eq(cache.get(key(202)),null)
 },
 "SFX and uncertain excluded, dialogue Boom retained" to {
 val rs=listOf(TextRegion("a",RegionKind.DIALOGUE,"Boom! Run!"), TextRegion("b",RegionKind.CAPTION,"Later"),TextRegion("c",RegionKind.SFX,"BOOM!"),TextRegion("d",RegionKind.UNKNOWN,"??"))
 val translation=PageTranslation.validated(rs,listOf("a" to "Бум! Беги!", "b" to "Позже"))
 eq(translation.blocks.keys,setOf("a","b"));check(translation.needsReview);eq(translation.unresolvedRegionIds,setOf("d"))
 cache.put(key(299),translation);eq(cache.get(key(299)),translation)
 check(!result().needsReview)
 for(reply in listOf(listOf("a" to "А"),listOf("a" to "А","b" to "Б","c" to "В"),listOf("a" to "А","a" to "Б"),listOf("a" to "","b" to "Б")))expectFailure{PageTranslation.validated(rs,reply)}
 },
 "quota rate limits and conservative reservations" to {
 val b=RequestBudget(4,100,2)
 check(!b.reserve(1,0,true));check(b.reserve(20,0));check(b.reserve(30,0));check(!b.reserve(1,1))
 b.retryAfter(70);check(!b.reserve(1,69));check(!b.reserve(51,70));check(b.reserve(50,70));check(!b.reserve(1,130))
 },
 "405 pages no cache key collision" to {
 for(p in pages)cache.put(p,result(p.page.toString()))
 eq(pages.map{cache.path(it)}.toSet().size,405)
 for(p in pages)eq(cache.get(p),result(p.page.toString()))
 },
 "retire late navigation leaves original available" to {
 q.move(pages,404,6.0,1.0,5)
 eq(q.pending(),emptyList());eq(q.take(5),null)
 })
 for((name,test)in checks){test();println("PASS: "+name)}
 println("TOTAL: "+checks.size)
 }finally{root.toFile().deleteRecursively()}
}
