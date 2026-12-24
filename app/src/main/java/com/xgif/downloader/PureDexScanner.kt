package com.xgif.downloader

import de.robv.android.xposed.XposedBridge
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Pure-Kotlin DEX scanner fallback that resolves X hook targets directly from classes*.dex
 * with zero native library dependency, in case libdexkit.so cannot be loaded by the host
 * Xposed/LSPosed framework or device page size.
 */
object PureDexScanner {
    private const val TAG = "XGifDownloader"

    private const val STR_GIF = "MediaContentGif(mediaId="
    private const val STR_VARIANT = "MediaVariant(url="
    private const val STR_SAVE_FALLBACK = "offline_videos_download_fallback"
    private val MENU_ENUM_FIELDS = setOf("Save", "LoadIn4k", "Speed", "Quality")

    // Dalvik opcode width in 16-bit code units (0 = unused/invalid -> advance 1)
    private val OPCODE_WIDTH = intArrayOf(
        // 0x00..0x0f
        1, 1, 2, 3, 1, 2, 3, 1, 2, 3, 1, 1, 1, 1, 1, 1,
        // 0x10..0x1f
        1, 1, 1, 2, 3, 2, 2, 3, 5, 2, 2, 3, 2, 1, 1, 2,
        // 0x20..0x2f
        2, 1, 2, 2, 3, 3, 3, 1, 1, 2, 3, 3, 3, 2, 2, 2,
        // 0x30..0x3f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1,
        // 0x40..0x4f
        1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0x50..0x5f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0x60..0x6f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 3,
        // 0x70..0x7f
        3, 3, 3, 1, 3, 3, 3, 3, 3, 1, 1, 1, 1, 1, 1, 1,
        // 0x80..0x8f
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0x90..0x9f
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xa0..0xaf
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xb0..0xbf
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xc0..0xcf
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xd0..0xdf
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        // 0xe0..0xef
        2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        // 0xf0..0xff
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 4, 4, 3, 3, 2, 2
    )

    private data class MethodMatch(
        val classDescriptor: String,
        val methodName: String,
        val paramDescriptors: List<String>
    )

    fun resolve(apkPath: String): XTargetResolver.Targets? {
        val startMs = System.currentTimeMillis()
        var gifClassDesc: String? = null
        var isDownloadableField: String? = null
        var variantClassDesc: String? = null
        var menuEnumDesc: String? = null
        var buildMenuMatch: MethodMatch? = null
        var saveMediaMatch: MethodMatch? = null

        val gifNeedle = STR_GIF.toByteArray(Charsets.UTF_8)
        val variantNeedle = STR_VARIANT.toByteArray(Charsets.UTF_8)
        val saveNeedle = STR_SAVE_FALLBACK.toByteArray(Charsets.UTF_8)
        val load4kNeedle = "LoadIn4k".toByteArray(Charsets.UTF_8)

        try {
            ZipFile(apkPath).use { zip ->
                val dexEntries = zip.entries().asSequence()
                    .filter { !it.isDirectory && it.name.startsWith("classes") && it.name.endsWith(".dex") }
                    .sortedBy { it.name }
                    .toList()

                // Pass 1: find MediaContentGif (+ isDownloadable), MediaVariant, MenuEnum, saveMedia
                val mediaCandidateDexBytes = ArrayList<ByteArray>()
                for (entry in dexEntries) {
                    val bytes = readAllBytes(zip.getInputStream(entry), entry.size.toInt().coerceAtLeast(65536))
                    val hasGif = indexOfBytes(bytes, gifNeedle) >= 0
                    val hasVariant = indexOfBytes(bytes, variantNeedle) >= 0
                    val hasSave = indexOfBytes(bytes, saveNeedle) >= 0
                    val hasMenu = indexOfBytes(bytes, load4kNeedle) >= 0

                    if (!hasGif && !hasVariant && !hasSave && !hasMenu) continue

                    val dex = DexView(bytes)
                    if (hasGif && gifClassDesc == null) {
                        val found = findClassWithStringAndBoolField(dex, STR_GIF)
                        if (found != null) {
                            gifClassDesc = found.first
                            isDownloadableField = found.second
                        }
                    }
                    if (hasVariant && variantClassDesc == null) {
                        variantClassDesc = findClassWithString(dex, STR_VARIANT)
                    }
                    if (hasMenu) {
                        if (menuEnumDesc == null) {
                            menuEnumDesc = findMenuEnum(dex)
                        }
                        mediaCandidateDexBytes.add(bytes)
                    }
                    if (hasSave && saveMediaMatch == null) {
                        saveMediaMatch = findSaveMediaMethod(dex)
                    }
                }

                val gifDesc = gifClassDesc ?: return null
                val dlField = isDownloadableField ?: return null
                val varDesc = variantClassDesc ?: return null
                val enumDesc = menuEnumDesc ?: return null
                val saveMatch = saveMediaMatch ?: return null

                // Pass 2: find buildMenuMethod referencing menuEnum.Save and gifClass.<isDownloadable>
                for (bytes in mediaCandidateDexBytes) {
                    val dex = DexView(bytes)
                    val match = findBuildMenuMethod(dex, enumDesc, gifDesc, dlField)
                    if (match != null) {
                        buildMenuMatch = match
                        break
                    }
                }

                val menuMatch = buildMenuMatch ?: return null
                val targets = XTargetResolver.Targets(
                    mediaContentGifClass = descriptorToClassName(gifDesc),
                    mediaVariantClass = descriptorToClassName(varDesc),
                    isDownloadableField = dlField,
                    buildMenuClass = descriptorToClassName(menuMatch.classDescriptor),
                    buildMenuMethod = menuMatch.methodName,
                    buildMenuMediaParamClass = descriptorToClassName(menuMatch.paramDescriptors[1]),
                    saveMediaClass = descriptorToClassName(saveMatch.classDescriptor),
                    saveMediaMethod = saveMatch.methodName,
                    saveMediaParamClass = descriptorToClassName(saveMatch.paramDescriptors[0])
                )
                XposedBridge.log("$TAG: PureDexScanner resolved targets in ${System.currentTimeMillis() - startMs}ms: $targets")
                return targets
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: PureDexScanner failed: ${t.message}")
            XposedBridge.log(t)
            return null
        }
    }

    private fun findClassWithString(dex: DexView, target: String): String? {
        val strIds = dex.findStringIdsContaining(target)
        if (strIds.isEmpty()) return null
        var result: String? = null
        dex.forEachClassDef { clsDesc, _, cdataOff ->
            if (result != null || cdataOff == 0) return@forEachClassDef
            dex.forEachMethodCode(cdataOff) { _, _, codeOff ->
                if (result == null && codeReferencesAnyString(dex, codeOff, strIds)) {
                    result = clsDesc
                }
            }
        }
        return result
    }

    private fun findClassWithStringAndBoolField(dex: DexView, target: String): Pair<String, String>? {
        val strIds = dex.findStringIdsContaining(target)
        if (strIds.isEmpty()) return null
        var result: Pair<String, String>? = null
        dex.forEachClassDef { clsDesc, _, cdataOff ->
            if (result != null || cdataOff == 0) return@forEachClassDef
            var matched = false
            dex.forEachMethodCode(cdataOff) { _, _, codeOff ->
                if (!matched && codeReferencesAnyString(dex, codeOff, strIds)) {
                    matched = true
                }
            }
            if (matched) {
                val boolField = dex.findFirstInstanceBooleanField(cdataOff)
                if (boolField != null) {
                    result = clsDesc to boolField
                }
            }
        }
        return result
    }

    private fun findMenuEnum(dex: DexView): String? {
        val fieldsByClass = HashMap<String, HashSet<String>>()
        for (i in 0 until dex.fieldIdsSize) {
            val clsDesc = dex.fieldClassDesc(i)
            if (!clsDesc.startsWith("Lcom/x/media/")) continue
            val fname = dex.fieldName(i)
            if (fname in MENU_ENUM_FIELDS && dex.fieldTypeDesc(i) == clsDesc) {
                fieldsByClass.getOrPut(clsDesc) { HashSet() }.add(fname)
            }
        }
        val candidates = fieldsByClass.filterValues { it.containsAll(MENU_ENUM_FIELDS) }.keys
        if (candidates.isEmpty()) return null
        var result: String? = null
        dex.forEachClassDef { clsDesc, superDesc, _ ->
            if (result == null && clsDesc in candidates && superDesc == "Ljava/lang/Enum;") {
                result = clsDesc
            }
        }
        return result
    }

    private fun findBuildMenuMethod(
        dex: DexView,
        menuEnumDesc: String,
        gifClassDesc: String,
        isDownloadableField: String
    ): MethodMatch? {
        val saveFieldId = dex.findFieldId(menuEnumDesc, "Save", menuEnumDesc)
        val dlFieldId = dex.findFieldId(gifClassDesc, isDownloadableField, "Z")
        if (saveFieldId < 0 || dlFieldId < 0) return null

        var match: MethodMatch? = null
        dex.forEachClassDef { clsDesc, _, cdataOff ->
            if (match != null || cdataOff == 0 || !clsDesc.startsWith("Lcom/x/media/")) return@forEachClassDef
            dex.forEachMethodCode(cdataOff) { methodIdx, accessFlags, codeOff ->
                if (match != null) return@forEachMethodCode
                if ((accessFlags and 0x0008) == 0) return@forEachMethodCode // must be static
                val params = dex.methodParams(methodIdx)
                if (params.size != 2 || params[0] != "Z") return@forEachMethodCode
                if (codeReferencesBothFields(dex, codeOff, saveFieldId, dlFieldId)) {
                    match = MethodMatch(clsDesc, dex.methodName(methodIdx), params)
                }
            }
        }
        return match
    }

    private fun findSaveMediaMethod(dex: DexView): MethodMatch? {
        val strIds = dex.findStringIdsContaining(STR_SAVE_FALLBACK)
        if (strIds.isEmpty()) return null

        var match: MethodMatch? = null
        dex.forEachClassDef { clsDesc, _, cdataOff ->
            if (match != null || cdataOff == 0 || !clsDesc.startsWith("Lcom/x/media/")) return@forEachClassDef
            dex.forEachMethodCode(cdataOff) { methodIdx, _, codeOff ->
                if (match != null) return@forEachMethodCode
                if (dex.methodReturnDesc(methodIdx) != "V") return@forEachMethodCode
                val params = dex.methodParams(methodIdx)
                if (params.size != 1) return@forEachMethodCode
                if (codeReferencesAnyString(dex, codeOff, strIds)) {
                    match = MethodMatch(clsDesc, dex.methodName(methodIdx), params)
                }
            }
        }
        return match
    }

    private fun codeReferencesAnyString(dex: DexView, codeOff: Int, targetStrIds: Set<Int>): Boolean {
        val insnsSize = dex.u32(codeOff + 12)
        val base = codeOff + 16
        var pos = 0
        while (pos < insnsSize) {
            val w = dex.u16(base + pos * 2)
            val op = w and 0xff
            if (op == 0x00 && w != 0) {
                pos += pseudoInstructionWidth(dex, base, pos, w)
                continue
            }
            if (op == 0x1a && pos + 1 < insnsSize) {
                val sid = dex.u16(base + (pos + 1) * 2)
                if (sid in targetStrIds) return true
            } else if (op == 0x1b && pos + 2 < insnsSize) {
                val sid = dex.u32(base + (pos + 1) * 2)
                if (sid in targetStrIds) return true
            }
            pos += OPCODE_WIDTH[op]
        }
        return false
    }

    private fun codeReferencesBothFields(dex: DexView, codeOff: Int, fid1: Int, fid2: Int): Boolean {
        val insnsSize = dex.u32(codeOff + 12)
        val base = codeOff + 16
        var found1 = false
        var found2 = false
        var pos = 0
        while (pos < insnsSize) {
            val w = dex.u16(base + pos * 2)
            val op = w and 0xff
            if (op == 0x00 && w != 0) {
                pos += pseudoInstructionWidth(dex, base, pos, w)
                continue
            }
            if (op in 0x52..0x6d && pos + 1 < insnsSize) {
                val fid = dex.u16(base + (pos + 1) * 2)
                if (fid == fid1) found1 = true
                if (fid == fid2) found2 = true
                if (found1 && found2) return true
            }
            pos += OPCODE_WIDTH[op]
        }
        return false
    }

    private fun pseudoInstructionWidth(dex: DexView, base: Int, pos: Int, ident: Int): Int {
        return when (ident) {
            0x0100 -> { // packed-switch-payload
                val size = dex.u16(base + (pos + 1) * 2)
                4 + size * 2
            }
            0x0200 -> { // sparse-switch-payload
                val size = dex.u16(base + (pos + 1) * 2)
                2 + size * 4
            }
            0x0300 -> { // fill-array-data-payload
                val elemWidth = dex.u16(base + (pos + 1) * 2)
                val size = dex.u32(base + (pos + 2) * 2)
                4 + (size * elemWidth + 1) / 2
            }
            else -> 1
        }
    }

    private fun descriptorToClassName(desc: String): String {
        return if (desc.startsWith("L") && desc.endsWith(";")) {
            desc.substring(1, desc.length - 1).replace('/', '.')
        } else {
            desc
        }
    }

    private fun readAllBytes(input: java.io.InputStream, initialCapacity: Int): ByteArray {
        input.use { ins ->
            val baos = ByteArrayOutputStream(initialCapacity)
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                baos.write(buf, 0, n)
            }
            return baos.toByteArray()
        }
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val first = needle[0]
        val max = haystack.size - needle.size
        var i = 0
        while (i <= max) {
            if (haystack[i] == first) {
                var j = 1
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) return i
            }
            i++
        }
        return -1
    }

    private class DexView(private val data: ByteArray) {
        private val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        val stringIdsSize: Int = u32(56)
        val stringIdsOff: Int = u32(60)
        val typeIdsSize: Int = u32(64)
        val typeIdsOff: Int = u32(68)
        val protoIdsSize: Int = u32(72)
        val protoIdsOff: Int = u32(76)
        val fieldIdsSize: Int = u32(80)
        val fieldIdsOff: Int = u32(84)
        val methodIdsSize: Int = u32(88)
        val methodIdsOff: Int = u32(92)
        val classDefsSize: Int = u32(96)
        val classDefsOff: Int = u32(100)

        private val stringCache = arrayOfNulls<String>(stringIdsSize)

        fun u16(off: Int): Int = buf.getShort(off).toInt() and 0xffff
        fun u32(off: Int): Int = buf.getInt(off)

        private fun readUleb128(pos: IntArray): Int {
            var result = 0
            var shift = 0
            var p = pos[0]
            while (true) {
                val b = data[p++].toInt() and 0xff
                result = result or ((b and 0x7f) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            pos[0] = p
            return result
        }

        fun stringAt(idx: Int): String {
            stringCache[idx]?.let { return it }
            val dataOff = u32(stringIdsOff + idx * 4)
            val p = intArrayOf(dataOff)
            readUleb128(p) // UTF-16 length
            val start = p[0]
            var end = start
            while (end < data.size && data[end] != 0.toByte()) end++
            val s = String(data, start, end - start, Charsets.UTF_8)
            stringCache[idx] = s
            return s
        }

        fun typeDesc(typeIdx: Int): String = stringAt(u32(typeIdsOff + typeIdx * 4))

        fun fieldClassDesc(fieldIdx: Int): String = typeDesc(u16(fieldIdsOff + fieldIdx * 8))
        fun fieldTypeDesc(fieldIdx: Int): String = typeDesc(u16(fieldIdsOff + fieldIdx * 8 + 2))
        fun fieldName(fieldIdx: Int): String = stringAt(u32(fieldIdsOff + fieldIdx * 8 + 4))

        fun methodName(methodIdx: Int): String = stringAt(u32(methodIdsOff + methodIdx * 8 + 4))

        fun methodReturnDesc(methodIdx: Int): String {
            val protoIdx = u16(methodIdsOff + methodIdx * 8 + 2)
            return typeDesc(u32(protoIdsOff + protoIdx * 12 + 4))
        }

        fun methodParams(methodIdx: Int): List<String> {
            val protoIdx = u16(methodIdsOff + methodIdx * 8 + 2)
            val paramsOff = u32(protoIdsOff + protoIdx * 12 + 8)
            if (paramsOff == 0) return emptyList()
            val count = u32(paramsOff)
            val list = ArrayList<String>(count)
            for (i in 0 until count) {
                list.add(typeDesc(u16(paramsOff + 4 + i * 2)))
            }
            return list
        }

        fun findStringIdsContaining(substr: String): Set<Int> {
            val out = HashSet<Int>()
            for (i in 0 until stringIdsSize) {
                if (stringAt(i).contains(substr)) out.add(i)
            }
            return out
        }

        fun findFieldId(clsDesc: String, name: String, typeDesc: String): Int {
            for (i in 0 until fieldIdsSize) {
                if (fieldName(i) == name && fieldClassDesc(i) == clsDesc && fieldTypeDesc(i) == typeDesc) {
                    return i
                }
            }
            return -1
        }

        inline fun forEachClassDef(block: (clsDesc: String, superDesc: String?, classDataOff: Int) -> Unit) {
            for (i in 0 until classDefsSize) {
                val off = classDefsOff + i * 32
                val clsIdx = u32(off)
                val superIdx = u32(off + 8)
                val cdataOff = u32(off + 24)
                val superDesc = if (superIdx == -1) null else typeDesc(superIdx)
                block(typeDesc(clsIdx), superDesc, cdataOff)
            }
        }

        fun findFirstInstanceBooleanField(classDataOff: Int): String? {
            val p = intArrayOf(classDataOff)
            val sfCount = readUleb128(p)
            val ifCount = readUleb128(p)
            readUleb128(p) // dmCount
            readUleb128(p) // vmCount
            repeat(sfCount) {
                readUleb128(p); readUleb128(p)
            }
            var fieldIdx = 0
            repeat(ifCount) {
                fieldIdx += readUleb128(p)
                val access = readUleb128(p)
                if ((access and 0x0008) == 0 && fieldTypeDesc(fieldIdx) == "Z") {
                    return fieldName(fieldIdx)
                }
            }
            return null
        }

        fun forEachMethodCode(classDataOff: Int, block: (methodIdx: Int, accessFlags: Int, codeOff: Int) -> Unit) {
            val p = intArrayOf(classDataOff)
            val sfCount = readUleb128(p)
            val ifCount = readUleb128(p)
            val dmCount = readUleb128(p)
            val vmCount = readUleb128(p)
            repeat(sfCount + ifCount) {
                readUleb128(p); readUleb128(p)
            }
            for (count in intArrayOf(dmCount, vmCount)) {
                var methodIdx = 0
                repeat(count) {
                    methodIdx += readUleb128(p)
                    val access = readUleb128(p)
                    val codeOff = readUleb128(p)
                    if (codeOff != 0) {
                        block(methodIdx, access, codeOff)
                    }
                }
            }
        }
    }
}
