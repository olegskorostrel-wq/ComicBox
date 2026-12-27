package com.comicbox.app.translation

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Collections
import kotlin.math.ceil

/** Stable original page ID; reader position is deliberately excluded. */
data class TranslationPageKey(val book: String, val page: Int, val fingerprint: String,
    val target: String, val recognitionVersion: String, val translationVersion: String,
    val layoutVersion: String) {
    init { require(page >= 0); require(listOf(book,fingerprint,target,recognitionVersion,translationVersion,layoutVersion).all { it.isNotBlank() && it.toByteArray().size <= 4096 }) }
    internal fun bytes() = payload { out ->
        out.writeInt(page)
        listOf(book,fingerprint,target,recognitionVersion,translationVersion,layoutVersion).forEach { out.string(it) }
    }
}

enum class RegionKind { DIALOGUE, CAPTION, SFX, UNKNOWN }
data class TextRegion(val id: String, val kind: RegionKind, val source: String)
class PageTranslation private constructor(blocks: Map<String,String>, unknown: Set<String>) {
    /** Cached known translations can be used, but unresolved regions must remain original and visible as review-needed. */
    val unresolvedRegionIds: Set<String> = Collections.unmodifiableSet(LinkedHashSet(unknown))
    val needsReview: Boolean get() = unresolvedRegionIds.isNotEmpty()
    val blocks: Map<String,String> = Collections.unmodifiableMap(LinkedHashMap(blocks))
    override fun equals(other: Any?) = other is PageTranslation && blocks == other.blocks && unresolvedRegionIds==other.unresolvedRegionIds
    override fun hashCode() = 31*blocks.hashCode()+unresolvedRegionIds.hashCode()
    companion object {
        /** Input categories must already have been classified; do not infer SFX from a word alone. */
        fun validated(regions: List<TextRegion>, reply: List<Pair<String,String>>): PageTranslation {
            require(regions.size <= MAX_BLOCKS && regions.map { it.id }.distinct().size == regions.size)
            val requested=regions.filter { it.kind == RegionKind.DIALOGUE || it.kind == RegionKind.CAPTION }
                .map { it.id }.toSet()
            require(reply.size == requested.size && reply.map { it.first }.toSet() == requested)
            return fromStorage(reply.toMap(),regions.filter { it.kind==RegionKind.UNKNOWN }.map { it.id }.toSet())
        }
        internal fun fromStorage(blocks: Map<String,String>, unknown:Set<String>): PageTranslation {
            require(blocks.size <= MAX_BLOCKS && blocks.all { (id,text) ->
                id.isNotBlank() && id.toByteArray().size <= 4096 &&
                text.isNotBlank() && text.toByteArray().size <= MAX_TEXT })
            require(blocks.size+unknown.size<=MAX_BLOCKS && unknown.none { it in blocks } && unknown.all { it.isNotBlank() && it.toByteArray().size<=4096 })
            require(blocks.entries.sumOf { (k,v) -> 8L+k.toByteArray().size+v.toByteArray().size } + unknown.sumOf { 4L+it.toByteArray().size } <= MAX_FILE-30000)
            return PageTranslation(blocks,unknown)
        }
    }
}
private const val MAX_BLOCKS = 1000
private const val MAX_TEXT = 65536
private const val MAX_FILE = 8*1024*1024
private const val FORMAT=2
private fun digest(bytes: ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes)
private fun hex(bytes: ByteArray)=bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
private fun payload(block: (DataOutputStream)->Unit): ByteArray =
    ByteArrayOutputStream().also { b->DataOutputStream(b).use(block) }.toByteArray()
private fun DataOutputStream.string(s:String) { val b=s.toByteArray(Charsets.UTF_8);writeInt(b.size);write(b) }
private fun DataInputStream.bytes(max:Int):ByteArray {
    val size=readInt();require(size in 0..max && size <= available())
    return ByteArray(size).also { readFully(it) }
}
private fun DataInputStream.string(max:Int)=bytes(max).toString(Charsets.UTF_8)

/** Versioned, digest-checked, per-page atomic disk cache. Call on an IO worker, not UI. */
class DiskTranslationCache(private val root:Path) {
    init { Files.createDirectories(root) }
    fun path(key:TranslationPageKey):Path = root.resolve(hex(digest(key.bytes())) + ".cbt")
    @Synchronized fun put(key:TranslationPageKey,translation:PageTranslation) {
        val bytes=payload { out ->
            out.writeInt(FORMAT)
            val k=key.bytes();out.writeInt(k.size);out.write(k)
            out.writeInt(translation.blocks.size)
            for((id,value) in translation.blocks) { out.string(id);out.string(value) }
            out.writeInt(translation.unresolvedRegionIds.size)
            translation.unresolvedRegionIds.forEach { out.string(it) }
        }
        require(bytes.size <= MAX_FILE)
        val tmp=Files.createTempFile(root,".pending-", ".tmp")
        try {
            Files.newOutputStream(tmp, StandardOpenOption.TRUNCATE_EXISTING).use {
                it.write(bytes); it.write(digest(bytes)); it.flush()
            }
            FileChannel.open(tmp,StandardOpenOption.WRITE).use { it.force(true) }
            // No fallback to a non-atomic write: leave old result intact if unsupported.
            Files.move(tmp,path(key),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }finally { Files.deleteIfExists(tmp) }
    }
    @Synchronized fun get(key:TranslationPageKey):PageTranslation? = try {
        val p=path(key)
        val length=Files.size(p)
        require(length in 36L..(MAX_FILE+32L))
        val file=Files.newInputStream(p).use { input ->
            // Limit allocation even if the file changed after the stat.
            val out=ByteArrayOutputStream()
            val buffer=ByteArray(8192)
            while(true) { val n=input.read(buffer);if(n<0)break;require(out.size()+n<=MAX_FILE+32);out.write(buffer,0,n) }
            out.toByteArray()
        }
        require(file.size>=36)
        val bytes=file.copyOfRange(0,file.size-32)
        require(MessageDigest.isEqual(digest(bytes),file.copyOfRange(file.size-32,file.size)))
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readInt()==FORMAT)
            require(input.bytes(30000).contentEquals(key.bytes()))
            val count=input.readInt();require(count in 0..MAX_BLOCKS)
            val blocks=linkedMapOf<String,String>()
            repeat(count) { val id=input.string(4096);require(id !in blocks);blocks[id]=input.string(MAX_TEXT) }
            val unknownCount=input.readInt();require(unknownCount in 0..(MAX_BLOCKS-count))
            val unknown=linkedSetOf<String>();repeat(unknownCount) { require(unknown.add(input.string(4096))) }
            require(input.read()==-1)
            PageTranslation.fromStorage(blocks,unknown)
        }
    } catch (_:Exception) { null } // missing, truncated, unsupported or corrupt cache is not ready
}

/** One active batch; identity is a ticket, not mutable reader position. */
class TranslationBatch internal constructor(keys:List<TranslationPageKey>) {
    val keys:List<TranslationPageKey> = Collections.unmodifiableList(ArrayList(keys))
    internal val written = mutableSetOf<TranslationPageKey>()
}
class ReadAheadQueue(private val cache:DiskTranslationCache) {
    private var retryKey:TranslationPageKey?=null
    @Synchronized fun retry(key:TranslationPageKey) { retryKey=key }
    private var order=emptyList<TranslationPageKey>()
    private var tail=false
    private var active:TranslationBatch?=null
    /** Call on the same IO worker as cache. Horizon is a policy input, not fixed production tuning. */
    @Synchronized fun move(pages:List<TranslationPageKey>, position:Int, secondsPerPage:Double,
        latencyP95:Double, minimumAhead:Int=1) {
        require(position in pages.indices && secondsPerPage.isFinite() && secondsPerPage>0 &&
            latencyP95.isFinite() && latencyP95>=0 && minimumAhead in 1..8)
        val ahead=maxOf(minimumAhead,ceil(latencyP95 / secondsPerPage).coerceAtMost(7.0).toInt()+1)
        val end=minOf(pages.size,position+1+ahead)
        tail=end==pages.size
        if (retryKey != pages[position]) retryKey=null
        // Previous page at lower priority; queued work outside horizon disappears on every move.
        order=(pages.subList(position,end)+pages.subList(maxOf(0,position-1),position)).distinct()
    }
    @Synchronized fun pending():List<TranslationPageKey> =
        order.filter { it !in (active?.keys ?: emptyList()) && (it==retryKey || cache.get(it)==null) }
    @Synchronized fun take(targetBatchSize:Int, allowPartial:Boolean=false):TranslationBatch? {
        require(targetBatchSize in 1..8)
        if(active!=null)return null
        val candidates=pending()
        if(candidates.isEmpty() || (candidates.size<targetBatchSize && !tail && !allowPartial))return null
        return TranslationBatch(candidates.take(targetBatchSize)).also { active=it }
    }
    @Synchronized fun complete(batch:TranslationBatch, results:Map<TranslationPageKey,PageTranslation>) {
        require(active===batch && results.keys==batch.keys.toSet())
        // Validated all IDs before writes; per-page persistence is atomic, not batch-wide.
        batch.keys.forEach { cache.put(it,results.getValue(it)) }
        active=null
    }
    /** Publish progressive results so a swipe never has to wait for the rest of a batch. */
    @Synchronized fun publish(batch:TranslationBatch, key:TranslationPageKey, result:PageTranslation) {
        require(active === batch && key in batch.keys && key !in batch.written)
        cache.put(key,result)
        if (key==retryKey) retryKey=null
        batch.written.add(key)
        if (batch.written.size == batch.keys.size) active=null
    }
    @Synchronized fun fail(batch:TranslationBatch) { if(active===batch)active=null }
}

/** Conservative reservation gate. Caller supplies monotonic seconds and recreates after verified quota reset. */
class RequestBudget(private var requests:Int,private var tokens:Int,private val perMinute:Int) {
    init { require(requests>=0 && tokens>=0 && perMinute>0) }
    private var earliest=0L
    private var previous=0L
    private val recent=ArrayDeque<Long>()
    @Synchronized fun retryAfter(monotonicSeconds:Long) { require(monotonicSeconds>=0);earliest=maxOf(earliest,monotonicSeconds) }
    @Synchronized fun reserve(estimatedTokens:Int, now:Long, paid:Boolean=false):Boolean {
        require(now>=previous)
        previous=now
        while(recent.isNotEmpty() && now-recent.first()>=60L)recent.removeFirst()
        if(paid || estimatedTokens<=0 || estimatedTokens>tokens || requests<=0 || now<earliest || recent.size>=perMinute)return false
        requests--;tokens-=estimatedTokens;recent.addLast(now);return true
    }
}
