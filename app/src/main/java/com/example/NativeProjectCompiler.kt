package com.example

import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class NativeCompileResult(
    val ok: Boolean,
    val entryRel: String = "index.html",
    val compiledJsCount: Int = 0,
    val vendorCount: Int = 0,
    val assetCount: Int = 0,
    val totalSizeBytes: Long = 0L,
    val compileTimeMs: Long = 0L,
    val cacheHits: Int = 0,
    val preloadedCount: Int = 0,
    val summary: String = "",
    val error: String = ""
)

object NativeProjectCompiler {

    private const val COMPILED_DIR = "_compiled"
    private const val MANIFEST_NAME = ".cowball_compiled.json"
    private const val COMPILER_VERSION = 6

    private val NON_RUNTIME_PKGS = setOf(
        "typescript", "vite", "vitest", "eslint", "prettier", "postcss",
        "autoprefixer", "tailwindcss", "tsx", "ts-node", "esbuild", "rollup",
        "terser", "sass", "less", "@vitejs/plugin-react", "@vitejs/plugin-react-swc"
    )

    private data class ModuleCompileOutcome(
        val rel: String,
        val outRel: String,
        val signature: String,
        val bareImports: Set<String>,
        val cssImports: List<String>,
        val fromCache: Boolean
    )

    fun isCompiled(slotDir: File): Boolean {
        val mf = File(slotDir, MANIFEST_NAME)
        if (!mf.exists()) return false
        return try {
            val obj = JSONObject(mf.readText(Charsets.UTF_8))
            if (obj.optInt("compilerVersion", 0) != COMPILER_VERSION) return false
            val entry = obj.optString("entry", "")
            entry.isNotEmpty() && File(slotDir, entry).exists()
        } catch (_: Throwable) {
            false
        }
    }

    fun getEntryRelativePath(slotDir: File): String {
        val mf = File(slotDir, MANIFEST_NAME)
        if (mf.exists()) {
            try {
                val entry = JSONObject(mf.readText(Charsets.UTF_8)).optString("entry", "")
                if (entry.isNotEmpty() && File(slotDir, entry).exists()) {
                    return entry
                }
            } catch (_: Throwable) {
            }
        }
        val compiledIdx = File(slotDir, "$COMPILED_DIR/index.html")
        if (compiledIdx.exists()) return "$COMPILED_DIR/index.html"
        return "index.html"
    }

    fun readManifest(slotDir: File): JSONObject? {
        val mf = File(slotDir, MANIFEST_NAME)
        if (!mf.exists()) return null
        return try {
            JSONObject(mf.readText(Charsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    fun compileSlot(
        slotDir: File,
        repoSlug: String = "",
        sharedVendorCacheDir: File? = null,
        maxWorkers: Int = 0,
        onProgress: (percent: Int, phase: String, fileName: String) -> Unit
    ): NativeCompileResult {
        val startMs = System.currentTimeMillis()
        if (!slotDir.exists()) {
            return NativeCompileResult(ok = false, error = "Папка сборки не существует")
        }

        val compiledRoot = File(slotDir, COMPILED_DIR)
        compiledRoot.mkdirs()

        val prevManifest = readManifest(slotDir)
        val canUseIncremental = prevManifest != null &&
            prevManifest.optInt("compilerVersion", 0) == COMPILER_VERSION
        val prevModulesObj = if (canUseIncremental) prevManifest?.optJSONObject("modules") else null
        val prevAssetsObj = if (canUseIncremental) prevManifest?.optJSONObject("assets") else null

        val rootPath = slotDir.canonicalPath
        val compiledCanonical = compiledRoot.canonicalPath
        val allSourceFiles = slotDir.walkTopDown()
            .filter { f ->
                f.isFile &&
                    !f.canonicalPath.startsWith(compiledCanonical + File.separator) &&
                    !f.canonicalPath.contains("${File.separator}_backups${File.separator}") &&
                    !f.canonicalPath.contains("${File.separator}.git${File.separator}") &&
                    !f.canonicalPath.contains("${File.separator}node_modules${File.separator}") &&
                    f.name != MANIFEST_NAME
            }
            .toList()

        val codeFiles = allSourceFiles.filter { f ->
            val rel = f.canonicalPath.removePrefix(rootPath)
                .trimStart(File.separatorChar)
                .replace(File.separatorChar, '/')
            val ext = f.extension.lowercase()
            ext in setOf("ts", "tsx", "js", "mjs", "jsx") && !isNonRuntimeCodeRel(rel, f.name)
        }.sortedBy { f ->
            val rel = f.canonicalPath.removePrefix(rootPath)
                .trimStart(File.separatorChar)
                .replace(File.separatorChar, '/')
            val entryRank = when {
                rel.startsWith("src/main.") || rel.startsWith("main.") -> "0_$rel"
                rel.startsWith("src/index.") || rel.startsWith("index.") -> "1_$rel"
                else -> "2_$rel"
            }
            entryRank
        }

        val staticAssets = allSourceFiles.filter { f ->
            val rel = f.canonicalPath.removePrefix(rootPath)
                .trimStart(File.separatorChar)
                .replace(File.separatorChar, '/')
            val ext = f.extension.lowercase()
            ext !in setOf("ts", "tsx", "js", "mjs", "jsx", "d.ts", "zip", "tar", "gz", "tgz", "7z", "rar", "map") &&
                !rel.startsWith("tools/") &&
                f.name != "vite.config.ts" &&
                f.name != "vite.config.js"
        }

        val indexFile = File(slotDir, "index.html")
        val indexText = if (indexFile.exists()) indexFile.readText(Charsets.UTF_8) else ""
        val hasRawTsOrSrcEntry = codeFiles.any {
            it.extension.equals("ts", true) || it.extension.equals("tsx", true)
        } || indexText.contains("/src/main.") || indexText.contains("./src/main.") || indexText.contains("src/index.")

        val pathAliases = readTsPathAliases(slotDir)
        val pkgVersions = readPackageDependencies(slotDir)

        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val workers = if (maxWorkers > 0) maxWorkers.coerceIn(1, 8) else cpuCores.coerceIn(2, 6)
        onProgress(58, "Многопоточная компиляция ($workers ядер • ${codeFiles.size} мод.)...", "")

        val pool = Executors.newFixedThreadPool(workers) { runnable ->
            Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                } catch (_: Throwable) {}
                runnable.run()
            }, "cowball-compiler")
        }

        val expectedRelOutputs = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val bareImports = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val collectedCss = linkedSetOf<String>()
        val newModulesJson = JSONObject()
        val newAssetsJson = JSONObject()

        val doneCodeCount = AtomicInteger(0)
        val cacheHitCount = AtomicInteger(0)
        val totalCode = codeFiles.size.coerceAtLeast(1)

        val compiledModuleRels = Collections.synchronizedList(mutableListOf<String>())

        try {
            val codeTasks = codeFiles.map { srcFile ->
                Callable {
                    val rel = srcFile.canonicalPath.removePrefix(rootPath)
                        .trimStart(File.separatorChar)
                        .replace(File.separatorChar, '/')
                    val outRel = mapToCompiledJsRel(rel, slotDir)
                    val outFile = File(compiledRoot, outRel)
                    val sig = "${srcFile.length()}:${srcFile.lastModified()}"

                    expectedRelOutputs.add(outRel)
                    compiledModuleRels.add(outRel)

                    val prevMod = prevModulesObj?.optJSONObject(rel)
                    if (prevMod != null && prevMod.optString("sig") == sig && outFile.exists() && outFile.length() > 0L) {
                        val bareArr = prevMod.optJSONArray("bare")
                        if (bareArr != null) {
                            for (k in 0 until bareArr.length()) {
                                val s = bareArr.optString(k)
                                if (s.isNotEmpty()) bareImports.add(s)
                            }
                        }
                        val cssList = buildListFromJsonArray(prevMod.optJSONArray("css"))
                        cacheHitCount.incrementAndGet()
                        val idx = doneCodeCount.incrementAndGet()
                        if (idx % 4 == 0 || idx == totalCode) {
                            val pct = 58 + (idx * 16 / totalCode)
                            onProgress(pct.coerceIn(58, 74), "Быстрый кэш модулей ($idx/${codeFiles.size})...", rel)
                        }
                        ModuleCompileOutcome(
                            rel = rel,
                            outRel = outRel,
                            signature = sig,
                            bareImports = buildSetFromJsonArray(bareArr),
                            cssImports = cssList,
                            fromCache = true
                        )
                    } else {
                        val raw = srcFile.readText(Charsets.UTF_8)
                        val ext = srcFile.extension.lowercase()
                        val localBare = linkedSetOf<String>()
                        val localCss = linkedSetOf<String>()

                        outFile.parentFile?.mkdirs()
                        val isClassicNonModuleJs = ext == "js" && !looksLikeEsModule(raw)
                        if (isClassicNonModuleJs || (!hasRawTsOrSrcEntry && raw.length > 150_000 && !rel.startsWith("src/"))) {
                            outFile.writeText(raw, Charsets.UTF_8)
                        } else {
                            val jsBody = if (ext == "ts" || ext == "tsx") {
                                transpileTsToJs(raw, isTsx = (ext == "tsx"))
                            } else {
                                raw
                            }
                            val currentDir = File(rel).parent?.replace(File.separatorChar, '/') ?: ""
                            val globFixed = expandViteMetaGlob(jsBody, currentDir, slotDir)
                            val envFixed = rewriteViteMetaEnv(globFixed)
                            val rewritten = rewriteImportsAndCollectDeps(
                                code = envFixed,
                                currentRelPath = rel,
                                slotDir = slotDir,
                                pathAliases = pathAliases,
                                bareImportsOut = localBare,
                                cssImportsOut = localCss
                            )
                            outFile.writeText(rewritten, Charsets.UTF_8)
                        }

                        bareImports.addAll(localBare)

                        val idx = doneCodeCount.incrementAndGet()
                        if (idx % 3 == 0 || idx == totalCode) {
                            val pct = 58 + (idx * 16 / totalCode)
                            onProgress(pct.coerceIn(58, 74), "Компиляция модулей ($idx/${codeFiles.size})...", rel)
                        }
                        ModuleCompileOutcome(
                            rel = rel,
                            outRel = outRel,
                            signature = sig,
                            bareImports = localBare,
                            cssImports = localCss.toList(),
                            fromCache = false
                        )
                    }
                }
            }

            val outcomes = pool.invokeAll(codeTasks).map { it.get() }
            outcomes.forEach { outcome ->
                collectedCss.addAll(outcome.cssImports)
                newModulesJson.put(outcome.rel, JSONObject().apply {
                    put("sig", outcome.signature)
                    put("out", outcome.outRel)
                    put("bare", JSONArray(outcome.bareImports.toList()))
                    put("css", JSONArray(outcome.cssImports))
                })
            }

            // Copy/optimize static assets in parallel, skipping unchanged files
            onProgress(75, "Оптимизация ресурсов (${staticAssets.size})...", "")
            val assetCount = AtomicInteger(0)
            val assetTasks = staticAssets.mapNotNull { asset ->
                val rel = asset.canonicalPath.removePrefix(rootPath)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                val cleanRel = if (rel.startsWith("public/")) rel.removePrefix("public/") else rel
                if (cleanRel == "index.html") {
                    null
                } else {
                    expectedRelOutputs.add(cleanRel)
                    Callable {
                        val outAsset = File(compiledRoot, cleanRel)
                        val sig = "${asset.length()}:${asset.lastModified()}"
                        val prevSig = prevAssetsObj?.optString(cleanRel, "") ?: ""
                        if (prevSig == sig && outAsset.exists() && outAsset.length() > 0L) {
                            cacheHitCount.incrementAndGet()
                        } else {
                            outAsset.parentFile?.mkdirs()
                            if (asset.extension.equals("css", ignoreCase = true)) {
                                val minifiedCss = minifyCss(asset.readText(Charsets.UTF_8))
                                writeTextAtomic(outAsset, minifiedCss)
                            } else {
                                copyFileAtomic(asset, outAsset, overwrite = true)
                            }
                            assetCount.incrementAndGet()
                        }
                        cleanRel to sig
                    }
                }
            }
            pool.invokeAll(assetTasks).forEach { fut ->
                val (cleanRel, sig) = fut.get()
                newAssetsJson.put(cleanRel, sig)
            }

            // Resolve bare npm imports in parallel using shared + slot vendor cache
            val sortedBare = bareImports.toList().sorted()
            onProgress(79, "Сборка внешних модулей (${sortedBare.size})...", "")
            val importMapObj = JSONObject()
            val vendorDir = File(compiledRoot, "vendor")
            vendorDir.mkdirs()
            sharedVendorCacheDir?.mkdirs()

            val vendorDone = AtomicInteger(0)
            val vendorCount = AtomicInteger(0)
            val totalVendors = sortedBare.size.coerceAtLeast(1)

            val vendorTasks = sortedBare.map { spec ->
                Callable {
                    val localRel = resolveAndBundleVendorSpec(spec, pkgVersions, vendorDir, sharedVendorCacheDir)
                    val done = vendorDone.incrementAndGet()
                    val pct = 79 + (done * 14 / totalVendors)
                    onProgress(pct.coerceIn(79, 93), "Подключение библиотек ($done/${sortedBare.size})...", spec)
                    spec to localRel
                }
            }

            pool.invokeAll(vendorTasks).forEach { fut ->
                val (spec, localRel) = fut.get()
                if (localRel != null) {
                    importMapObj.put(spec, "./$localRel")
                    expectedRelOutputs.add(localRel)
                    vendorCount.incrementAndGet()
                }
            }

            // Preserve any transitive dep_*.mjs inside vendor/
            vendorDir.listFiles()?.forEach { vf ->
                if (vf.isFile) expectedRelOutputs.add("vendor/${vf.name}")
            }

            expectedRelOutputs.add("index.html")
            onProgress(95, "Генерация modulepreload и точки входа...", "_compiled/index.html")
            val preloadModules = buildPreloadModuleList(
                compiledModuleRels = compiledModuleRels,
                importMap = importMapObj
            )

            val createdEntries = linkedSetOf<String>()
            if (indexFile.exists()) {
                val compiledHtml = rewriteIndexHtml(
                    html = indexText,
                    importMap = importMapObj,
                    extraCssLinks = collectedCss.toList(),
                    preloadModules = preloadModules,
                    slotDir = slotDir,
                    compiledRoot = compiledRoot,
                    createdEntriesOut = createdEntries
                )
                expectedRelOutputs.addAll(createdEntries)
                cleanupStaleCompiledFiles(compiledRoot, expectedRelOutputs)
                File(compiledRoot, "index.html").writeText(compiledHtml, Charsets.UTF_8)
            } else {
                cleanupStaleCompiledFiles(compiledRoot, expectedRelOutputs)
                val fallbackEntry = findFallbackEntryJs(compiledRoot) ?: "src/main.js"
                val generatedHtml = buildFallbackIndexHtml(
                    title = repoSlug.ifEmpty { "Cowball 3D" },
                    importMap = importMapObj,
                    extraCssLinks = collectedCss.toList(),
                    preloadModules = preloadModules,
                    entryJsRel = fallbackEntry
                )
                File(compiledRoot, "index.html").writeText(generatedHtml, Charsets.UTF_8)
            }

            val compiledSize = computeDirSize(compiledRoot)
            val compileTimeMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            val manifest = JSONObject().apply {
                put("ok", true)
                put("compilerVersion", COMPILER_VERSION)
                put("entry", "$COMPILED_DIR/index.html")
                put("repo", repoSlug)
                put("compiledAt", System.currentTimeMillis())
                put("compileTimeMs", compileTimeMs)
                put("compiledJsCount", codeFiles.size)
                put("vendorCount", vendorCount.get())
                put("assetCount", staticAssets.size)
                put("cacheHits", cacheHitCount.get())
                put("preloadedCount", preloadModules.size)
                put("compiledSizeBytes", compiledSize)
                put("bareImports", JSONArray(sortedBare))
                put("modules", newModulesJson)
                put("assets", newAssetsJson)
            }
            File(slotDir, MANIFEST_NAME).writeText(manifest.toString(2), Charsets.UTF_8)
            onProgress(100, "Готово за ${compileTimeMs} мс", "_compiled/index.html")

            return NativeCompileResult(
                ok = true,
                entryRel = "$COMPILED_DIR/index.html",
                compiledJsCount = codeFiles.size,
                vendorCount = vendorCount.get(),
                assetCount = staticAssets.size,
                totalSizeBytes = compiledSize,
                compileTimeMs = compileTimeMs,
                cacheHits = cacheHitCount.get(),
                preloadedCount = preloadModules.size,
                summary = "Собрано ${codeFiles.size} JS-модулей, ${vendorCount.get()} библ., ${preloadModules.size} preload за ${compileTimeMs} мс"
            )
        } finally {
            pool.shutdown()
        }
    }

    fun recompileSingleFile(
        slotDir: File,
        relPath: String,
        sharedVendorCacheDir: File? = null
    ): Boolean {
        return try {
            val cleanRel = relPath.trimStart('/').replace('\\', '/')
            val compiledRoot = File(slotDir, COMPILED_DIR)
            if (!compiledRoot.exists()) return false
            val srcFile = File(slotDir, cleanRel)
            if (!srcFile.exists() || !srcFile.isFile) return false

            val pathAliases = readTsPathAliases(slotDir)
            val ext = srcFile.extension.lowercase()
            if (cleanRel == "index.html") {
                val manifest = readManifest(slotDir)
                val bareList = mutableSetOf<String>()
                manifest?.optJSONArray("bareImports")?.let { arr ->
                    for (i in 0 until arr.length()) bareList.add(arr.optString(i))
                }
                val pkgVersions = readPackageDependencies(slotDir)
                val importMap = JSONObject()
                val vendorDir = File(compiledRoot, "vendor")
                bareList.forEach { spec ->
                    val safeName = sanitizeVendorFileName(spec)
                    if (File(vendorDir, safeName).exists()) {
                        importMap.put(spec, "./vendor/$safeName")
                    } else {
                        resolveAndBundleVendorSpec(spec, pkgVersions, vendorDir, sharedVendorCacheDir)?.let {
                            importMap.put(spec, "./$it")
                        }
                    }
                }
                val compiledRootEntrySet = linkedSetOf<String>()
                val htmlOut = rewriteIndexHtml(
                    html = srcFile.readText(Charsets.UTF_8),
                    importMap = importMap,
                    extraCssLinks = emptyList(),
                    preloadModules = emptyList(),
                    slotDir = slotDir,
                    compiledRoot = compiledRoot,
                    createdEntriesOut = compiledRootEntrySet
                )
                File(compiledRoot, "index.html").writeText(htmlOut, Charsets.UTF_8)
                return true
            }

            if (ext in setOf("ts", "tsx", "js", "mjs", "jsx")) {
                val raw = srcFile.readText(Charsets.UTF_8)
                val outFile = File(compiledRoot, mapToCompiledJsRel(cleanRel, slotDir))
                outFile.parentFile?.mkdirs()
                if (ext == "js" && !looksLikeEsModule(raw)) {
                    outFile.writeText(raw, Charsets.UTF_8)
                    return true
                }
                val jsBody = if (ext == "ts" || ext == "tsx") transpileTsToJs(raw, isTsx = (ext == "tsx")) else raw
                val currentDir = File(cleanRel).parent?.replace(File.separatorChar, '/') ?: ""
                val globFixed = expandViteMetaGlob(jsBody, currentDir, slotDir)
                val envFixed = rewriteViteMetaEnv(globFixed)
                val bare = linkedSetOf<String>()
                val css = linkedSetOf<String>()
                val rewritten = rewriteImportsAndCollectDeps(envFixed, cleanRel, slotDir, pathAliases, bare, css)
                outFile.writeText(rewritten, Charsets.UTF_8)
                return true
            }

            val targetRel = if (cleanRel.startsWith("public/")) cleanRel.removePrefix("public/") else cleanRel
            val outAsset = File(compiledRoot, targetRel)
            outAsset.parentFile?.mkdirs()
            if (ext == "css") {
                outAsset.writeText(minifyCss(srcFile.readText(Charsets.UTF_8)), Charsets.UTF_8)
            } else {
                srcFile.copyTo(outAsset, overwrite = true)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildSetFromJsonArray(arr: JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        val set = linkedSetOf<String>()
        for (i in 0 until arr.length()) {
            val v = arr.optString(i)
            if (v.isNotEmpty()) set.add(v)
        }
        return set
    }

    private fun buildListFromJsonArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val list = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i)
            if (v.isNotEmpty()) list.add(v)
        }
        return list
    }

    private fun cleanupStaleCompiledFiles(compiledRoot: File, expectedRelOutputs: Set<String>) {
        val rootPath = compiledRoot.canonicalPath
        compiledRoot.walkTopDown()
            .filter { it.isFile }
            .forEach { f ->
                val rel = f.canonicalPath.removePrefix(rootPath)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (rel !in expectedRelOutputs) {
                    f.delete()
                }
            }
    }

    private fun buildPreloadModuleList(
        compiledModuleRels: List<String>,
        importMap: JSONObject
    ): List<String> {
        val preloads = linkedSetOf<String>()
        // Prioritize core vendor bundles first, then project modules
        val impKeys = importMap.keys()
        while (impKeys.hasNext()) {
            val k = impKeys.next()
            val v = importMap.optString(k)
            if (v.startsWith("./vendor/")) {
                preloads.add(v)
            }
        }
        compiledModuleRels.sorted()
            .filter { rel ->
                !rel.startsWith("src/legacy/") &&
                    !rel.startsWith("src/legacy-min/") &&
                    !rel.endsWith(".worker.js")
            }
            .take(36)
            .forEach { rel ->
                preloads.add("./$rel")
            }
        return preloads.toList()
    }

    private fun readTsPathAliases(slotDir: File): Map<String, String> {
        val aliases = linkedMapOf<String, String>()
        val tsConfig = File(slotDir, "tsconfig.json")
        if (tsConfig.exists()) {
            try {
                // Strip simple line comments so JSONObject can parse tsconfig.json
                val cleaned = tsConfig.readText(Charsets.UTF_8)
                    .replace(Regex("""(?m)^\s*//.*$"""), "")
                    .replace(Regex("""/\*[\s\S]*?\*/"""), "")
                val obj = JSONObject(cleaned)
                val paths = obj.optJSONObject("compilerOptions")?.optJSONObject("paths")
                if (paths != null) {
                    val keys = paths.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val arr = paths.optJSONArray(k)
                        val target = arr?.optString(0) ?: ""
                        if (k.endsWith("/*") && target.endsWith("/*")) {
                            val prefix = k.removeSuffix("*")
                            val targetPrefix = target.removeSuffix("*").trimStart('.', '/')
                            aliases[prefix] = targetPrefix
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        if (!aliases.containsKey("@/") && File(slotDir, "src").isDirectory) {
            aliases["@/"] = "src/"
        }
        return aliases
    }

    private fun isNonRuntimeCodeRel(relPath: String, fileName: String): Boolean {
        val lowerRel = relPath.lowercase()
        val lowerName = fileName.lowercase()
        return lowerRel.startsWith("tools/") ||
            lowerRel.startsWith("scripts/") ||
            lowerRel.contains("/__tests__/") ||
            lowerName.contains(".test.") ||
            lowerName.contains(".spec.") ||
            lowerName.startsWith("vite.config.") ||
            lowerName.startsWith("vitest.config.") ||
            lowerName.startsWith("tailwind.config.") ||
            lowerName.startsWith("postcss.config.") ||
            lowerName.endsWith(".d.ts")
    }

    private fun looksLikeEsModule(code: String): Boolean {
        val head = if (code.length > 65_536) code.take(65_536) else code
        return Regex("""(?m)^\s*(?:import|export)\s+(?:[A-Za-z_$*{'"/]|type\b)""").containsMatchIn(head) ||
            head.contains("import.meta.")
    }

    private fun rewriteViteMetaEnv(js: String): String {
        if (!js.contains("import.meta.")) return js
        return js
            .replace("import.meta.env", """({DEV:false,PROD:true,SSR:false,MODE:"production",BASE_URL:"./"})""")
            .replace("import.meta.hot", "undefined")
    }

    private fun expandViteMetaGlob(js: String, currentDir: String, slotDir: File): String {
        if (!js.contains("import.meta.glob")) return js
        val out = StringBuilder(js.length + 512)
        val hoistedImports = mutableListOf<String>()
        var globImportIdx = 0
        var i = 0
        val n = js.length

        while (i < n) {
            val ch = js[i]
            // Preserve comments and strings intact
            if (ch == '/' && i + 1 < n && js[i + 1] == '/') {
                val end = js.indexOf('\n', i + 2).let { if (it < 0) n else it }
                out.append(js, i, end)
                i = end
                continue
            }
            if (ch == '/' && i + 1 < n && js[i + 1] == '*') {
                val end = js.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                out.append(js, i, end)
                i = end
                continue
            }
            if (ch == '\'' || ch == '"' || ch == '`') {
                val q = ch
                val start = i++
                var braceDepth = 0
                while (i < n) {
                    val c = js[i]
                    if (c == '\\') {
                        i = (i + 2).coerceAtMost(n)
                    } else if (q == '`' && c == '$' && i + 1 < n && js[i + 1] == '{') {
                        braceDepth++
                        i += 2
                    } else if (q == '`' && braceDepth > 0) {
                        if (c == '\'' || c == '"') {
                            val iq = c
                            i++
                            while (i < n) {
                                if (js[i] == '\\') i += 2
                                else if (js[i] == iq) { i++; break }
                                else i++
                            }
                        } else {
                            if (c == '{') braceDepth++
                            else if (c == '}') braceDepth--
                            i++
                        }
                    } else if (c == q) {
                        i++
                        break
                    } else {
                        i++
                    }
                }
                out.append(js, start, i)
                continue
            }

            if (js.startsWith("import.meta.glob", i)) {
                val prevOk = i == 0 || (!js[i - 1].isLetterOrDigit() && js[i - 1] != '_' && js[i - 1] != '$')
                var p = i + "import.meta.glob".length
                while (p < n && js[p].isWhitespace()) p++
                if (prevOk && p < n && js[p] == '(') {
                    val closeIdx = findMatchingParenInSource(js, p)
                    if (closeIdx > p) {
                        val argsRaw = js.substring(p + 1, closeIdx)
                        val replacement = buildMetaGlobObjectExpr(
                            argsRaw = argsRaw,
                            currentDir = currentDir,
                            slotDir = slotDir,
                            hoistedImportsOut = hoistedImports,
                            nextGlobIdx = { globImportIdx++ }
                        )
                        out.append(replacement)
                        i = closeIdx + 1
                        continue
                    }
                }
            }
            out.append(ch)
            i++
        }

        return if (hoistedImports.isEmpty()) {
            out.toString()
        } else {
            hoistedImports.joinToString("\n") + "\n" + out.toString()
        }
    }

    private fun findMatchingParenInSource(src: String, openParenIdx: Int): Int {
        var depth = 0
        var i = openParenIdx
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    i = src.indexOf('\n', i + 2).let { if (it < 0) n else it + 1 }
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    i = src.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                }
                c == '\'' || c == '"' -> {
                    i++
                    while (i < n) {
                        if (src[i] == '\\') i += 2
                        else if (src[i] == c) { i++; break }
                        else i++
                    }
                }
                c == '`' -> {
                    i++
                    while (i < n) {
                        if (src[i] == '\\') i += 2
                        else if (src[i] == '`') { i++; break }
                        else i++
                    }
                }
                c == '(' -> { depth++; i++ }
                c == ')' -> {
                    depth--
                    if (depth == 0) return i
                    i++
                }
                else -> i++
            }
        }
        return -1
    }

    private fun buildMetaGlobObjectExpr(
        argsRaw: String,
        currentDir: String,
        slotDir: File,
        hoistedImportsOut: MutableList<String>,
        nextGlobIdx: () -> Int
    ): String {
        // Split top-level first argument (string or array) from optional options object
        var depth = 0
        var commaIdx = -1
        var k = 0
        while (k < argsRaw.length) {
            val c = argsRaw[k]
            if (c == '\'' || c == '"') {
                k++
                while (k < argsRaw.length) {
                    if (argsRaw[k] == '\\') k += 2
                    else if (argsRaw[k] == c) { k++; break }
                    else k++
                }
                continue
            }
            when (c) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth = (depth - 1).coerceAtLeast(0)
                ',' -> if (depth == 0) { commaIdx = k; break }
            }
            k++
        }

        val patternPart = if (commaIdx >= 0) argsRaw.substring(0, commaIdx) else argsRaw
        val optsPart = if (commaIdx >= 0) argsRaw.substring(commaIdx + 1) else ""

        val patterns = Regex("""['"]([^'"]+)['"]""").findAll(patternPart).map { it.groupValues[1] }.toList()
        if (patterns.isEmpty()) return "({})"

        val eager = Regex("""\beager\s*:\s*true\b""").containsMatchIn(optsPart)
        val isRaw = Regex("""\bquery\s*:\s*['"]\?raw['"]|\bas\s*:\s*['"]raw['"]""").containsMatchIn(optsPart)
        val isUrl = Regex("""\bquery\s*:\s*['"]\?url['"]|\bas\s*:\s*['"]url['"]""").containsMatchIn(optsPart)
        val importName = Regex("""\bimport\s*:\s*['"]([^'"]+)['"]""").find(optsPart)?.groupValues?.get(1) ?: ""

        val posMatchers = mutableListOf<Pair<Boolean, Regex>>()
        val negMatchers = mutableListOf<Regex>()
        patterns.forEach { rawPat ->
            val isNeg = rawPat.startsWith("!")
            val cleanPat = if (isNeg) rawPat.removePrefix("!") else rawPat
            val isRootRel = cleanPat.startsWith("/")
            val expandedList = expandGlobBraces(cleanPat)
            expandedList.forEach { exp ->
                val normPat = if (isRootRel) {
                    exp.trimStart('/')
                } else {
                    resolveRelPath(currentDir, exp)
                }
                val rx = globPatternToRegex(normPat)
                if (isNeg) negMatchers.add(rx) else posMatchers.add(isRootRel to rx)
            }
        }

        val rootPath = slotDir.canonicalPath
        val matched = mutableListOf<Pair<String, Boolean>>()
        slotDir.walkTopDown()
            .filter { f ->
                f.isFile &&
                    !f.canonicalPath.contains("${File.separator}_compiled${File.separator}") &&
                    !f.canonicalPath.contains("${File.separator}_backups${File.separator}") &&
                    !f.canonicalPath.contains("${File.separator}.git${File.separator}") &&
                    !f.canonicalPath.contains("${File.separator}node_modules${File.separator}") &&
                    f.name != MANIFEST_NAME
            }
            .forEach { f ->
                val rel = f.canonicalPath.removePrefix(rootPath)
                    .trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                val posHit = posMatchers.firstOrNull { it.second.matches(rel) }
                if (posHit != null && negMatchers.none { it.matches(rel) }) {
                    matched.add(rel to posHit.first)
                }
            }

        matched.sortBy { it.first }
        if (matched.isEmpty()) return "({})"

        val entries = matched.joinToString(", ") { (rel, isRootRel) ->
            val keyStr = if (isRootRel) "/$rel" else makeRelativePath(currentDir, rel).let { if (it.startsWith(".")) it else "./$it" }
            val ext = rel.substringAfterLast('.', "").lowercase()
            val isCode = ext in setOf("ts", "tsx", "js", "mjs", "jsx")
            val targetCompiledRel = when {
                rel.startsWith("public/") -> rel.removePrefix("public/")
                isCode && !isRaw && !isUrl -> mapToCompiledJsRel(rel, slotDir)
                else -> rel
            }
            val relFromCurrent = makeRelativePath(currentDir, targetCompiledRel).let { if (it.startsWith(".")) it else "./$it" }
            val urlExpr = "new URL(${quoteJsString(relFromCurrent)}, import.meta.url).href"
            val valExpr = when {
                isRaw -> if (eager) {
                    "await (await fetch($urlExpr)).text()"
                } else {
                    "() => fetch($urlExpr).then((r) => r.text())"
                }
                isUrl || !isCode -> if (eager) {
                    urlExpr
                } else {
                    "() => Promise.resolve($urlExpr)"
                }
                eager -> {
                    val varId = "__cbGlob_${nextGlobIdx()}"
                    val quotedSpec = quoteJsString(relFromCurrent)
                    val stmt = when {
                        importName == "default" -> "import $varId from $quotedSpec;"
                        importName.isNotEmpty() -> "import { $importName as $varId } from $quotedSpec;"
                        else -> "import * as $varId from $quotedSpec;"
                    }
                    hoistedImportsOut.add(stmt)
                    varId
                }
                else -> "() => import(${quoteJsString(relFromCurrent)})"
            }
            "${quoteJsString(keyStr)}: $valExpr"
        }
        return "({ $entries })"
    }

    private fun quoteJsString(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun expandGlobBraces(pattern: String): List<String> {
        val open = pattern.indexOf('{')
        if (open < 0) return listOf(pattern)
        val close = pattern.indexOf('}', open + 1)
        if (close < 0) return listOf(pattern)
        val prefix = pattern.substring(0, open)
        val suffix = pattern.substring(close + 1)
        val choices = pattern.substring(open + 1, close).split(',')
        val out = mutableListOf<String>()
        for (c in choices) {
            out.addAll(expandGlobBraces(prefix + c.trim() + suffix))
        }
        return out
    }

    private fun globPatternToRegex(pattern: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < pattern.length) {
            when {
                pattern.startsWith("/**/", i) -> {
                    sb.append("(?:/.*)?/")
                    i += 4
                }
                pattern.startsWith("**/", i) -> {
                    sb.append("(?:.*/)?")
                    i += 3
                }
                pattern.startsWith("**", i) -> {
                    sb.append(".*")
                    i += 2
                }
                pattern[i] == '*' -> {
                    sb.append("[^/]*")
                    i++
                }
                pattern[i] == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                pattern[i] in ".+()[]^\$|\\" -> {
                    sb.append('\\').append(pattern[i])
                    i++
                }
                else -> {
                    sb.append(pattern[i])
                    i++
                }
            }
        }
        sb.append('$')
        return Regex(sb.toString())
    }

    private fun minifyCss(css: String): String {
        return css
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .replace(Regex("""\s+"""), " ")
            .replace(Regex("""\s*([{};:,>~])\s*"""), "$1")
            .trim()
    }

    private fun readPackageDependencies(slotDir: File): Map<String, String> {
        val pkgFile = File(slotDir, "package.json")
        if (!pkgFile.exists()) return emptyMap()
        val map = linkedMapOf<String, String>()
        try {
            val json = JSONObject(pkgFile.readText(Charsets.UTF_8))
            listOf("dependencies", "devDependencies").forEach { blockName ->
                val obj = json.optJSONObject(blockName) ?: return@forEach
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val pkg = keys.next()
                    if (!pkg.startsWith("@types/") && pkg !in NON_RUNTIME_PKGS) {
                        val rawVer = obj.optString(pkg, "").trim()
                        val cleanVer = Regex("""\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?""").find(rawVer)?.value
                        if (cleanVer != null && !rawVer.startsWith("workspace:") && !rawVer.startsWith("file:")) {
                            map[pkg] = cleanVer
                        } else if (!map.containsKey(pkg)) {
                            map[pkg] = "latest"
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return map
    }

    private fun mapToCompiledJsRel(rel: String, slotDir: File? = null): String {
        val clean = rel.trimStart('/')
        val lower = clean.lowercase()
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return clean

        val stem = when {
            lower.endsWith(".tsx") -> clean.dropLast(4)
            lower.endsWith(".jsx") -> clean.dropLast(4)
            lower.endsWith(".ts") -> clean.dropLast(3)
            else -> return clean
        }

        if (slotDir != null) {
            // Disambiguate projects where e.g. both src/main.ts and src/main.tsx exist in the same folder
            val higherPrecedenceExts = when {
                lower.endsWith(".ts") -> listOf(".js", ".mjs")
                lower.endsWith(".jsx") -> listOf(".js", ".mjs", ".ts")
                lower.endsWith(".tsx") -> listOf(".js", ".mjs", ".ts", ".jsx")
                else -> emptyList()
            }
            if (higherPrecedenceExts.any { ext -> File(slotDir, "$stem$ext").isFile }) {
                return "$clean.js"
            }
        }

        return "$stem.js"
    }

    private fun findFallbackEntryJs(compiledRoot: File): String? {
        val candidates = listOf("src/main.tsx.js", "src/main.js", "src/index.tsx.js", "src/index.js", "main.js", "index.js")
        candidates.forEach { c ->
            if (File(compiledRoot, c).exists()) return c
        }
        val firstJs = compiledRoot.walkTopDown()
            .firstOrNull { it.isFile && it.extension == "js" && !it.canonicalPath.contains("${File.separator}vendor${File.separator}") }
            ?: return null
        return firstJs.canonicalPath.removePrefix(compiledRoot.canonicalPath)
            .trimStart(File.separatorChar)
            .replace(File.separatorChar, '/')
    }

    private fun rewriteIndexHtml(
        html: String,
        importMap: JSONObject,
        extraCssLinks: List<String>,
        preloadModules: List<String>,
        slotDir: File,
        compiledRoot: File,
        createdEntriesOut: MutableSet<String>
    ): String {
        var out = html
        var entryCounter = 0

        val scriptRegex = Regex("""(<script\b[^>]*\bsrc\s*=\s*["'])([^"']+)(["'][^>]*>)""", RegexOption.IGNORE_CASE)
        out = scriptRegex.replace(out) { m ->
            val prefix = m.groupValues[1]
            val src = m.groupValues[2]
            val suffix = m.groupValues[3]
            if (src.startsWith("http") || src.startsWith("//") || src.startsWith("data:")) {
                m.value
            } else {
                val noQuery = src.substringBefore('?').substringBefore('#')
                val norm = noQuery.trimStart('/').removePrefix("./")
                val mapped = mapToCompiledJsRel(norm, slotDir)
                if (mapped.endsWith(".js") || mapped.endsWith(".mjs")) {
                    val bundleName = if (entryCounter == 0) "app.bundle.js" else "app.bundle.$entryCounter.js"
                    entryCounter++
                    File(compiledRoot, bundleName).writeText("import './$mapped';\n", Charsets.UTF_8)
                    createdEntriesOut.add(bundleName)
                    "$prefix./$bundleName$suffix"
                } else {
                    "$prefix./$norm$suffix"
                }
            }
        }

        val inlineScriptRegex = Regex("""(<script\b(?![^>]*\bsrc\s*=)[^>]*>)([\s\S]*?)(</script>)""", RegexOption.IGNORE_CASE)
        out = inlineScriptRegex.replace(out) { m ->
            val openTag = m.groupValues[1]
            val body = m.groupValues[2]
            val closeTag = m.groupValues[3]
            if (body.isBlank() || !openTag.contains("module", ignoreCase = true)) {
                m.value
            } else {
                val tsCleaned = transpileTsToJs(body, isTsx = false)
                val globFixed = expandViteMetaGlob(tsCleaned, "", slotDir)
                val envFixed = rewriteViteMetaEnv(globFixed)
                val bare = linkedSetOf<String>()
                val css = linkedSetOf<String>()
                val rewritten = rewriteImportsAndCollectDeps(envFixed, "index.html", slotDir, readTsPathAliases(slotDir), bare, css)
                "$openTag$rewritten$closeTag"
            }
        }

        val attrRegex = Regex("""(\b(?:href|src)\s*=\s*["'])/([^/"'][^"']*)(["'])""", RegexOption.IGNORE_CASE)
        out = attrRegex.replace(out) { m ->
            val clean = m.groupValues[2]
            val publicRemoved = if (clean.startsWith("public/")) clean.removePrefix("public/") else clean
            val mapped = if (publicRemoved.endsWith(".ts") || publicRemoved.endsWith(".tsx") || publicRemoved.endsWith(".jsx")) {
                mapToCompiledJsRel(publicRemoved, slotDir)
            } else publicRemoved
            "${m.groupValues[1]}./$mapped${m.groupValues[3]}"
        }

        val cssTags = extraCssLinks
            .map { it.trimStart('/').removePrefix("./").removePrefix("public/") }
            .distinct()
            .filter { File(slotDir, it).exists() || File(slotDir, "public/$it").exists() }
            .joinToString("\n  ") { """<link rel="stylesheet" href="./$it" />""" }

        val importMapTag = if (importMap.length() > 0) {
            val jsonObj = JSONObject().put("imports", importMap)
            """<script type="importmap">${jsonObj}</script>"""
        } else ""

        val preloadTags = preloadModules
            .distinct()
            .joinToString("\n  ") { """<link rel="modulepreload" href="$it" />""" }

        val sourceGuardCleanupScript = if (out.contains("не может запуститься из исходного HTML")) {
            """<script>(function(){function hideWarn(){try{if(window.__cowballRuntimeErrors>0)return;var nodes=document.querySelectorAll('div,section,main,aside');for(var i=0;i<nodes.length;i++){var el=nodes[i];if(el.children&&el.textContent&&el.textContent.indexOf('не может запуститься из исходного HTML')!==-1&&el.offsetHeight>0){var hasInner=false;for(var c=0;c<el.children.length;c++){if(el.children[c].textContent&&el.children[c].textContent.indexOf('не может запуститься из исходного HTML')!==-1){hasInner=true;break;}}if(!hasInner||el.id||el.className){el.style.display='none';}}}}catch(e){}}window.__cowballRuntimeErrors=0;window.addEventListener('error',function(){window.__cowballRuntimeErrors++;});window.addEventListener('unhandledrejection',function(){window.__cowballRuntimeErrors++;});function checkCanvas(){if(document.querySelector('canvas')){hideWarn();return true;}return false;}document.addEventListener('DOMContentLoaded',function(){if(!checkCanvas()){try{var obs=new MutationObserver(function(){if(checkCanvas())obs.disconnect();});obs.observe(document.documentElement,{childList:true,subtree:true});setTimeout(function(){obs.disconnect();checkCanvas();},2500);}catch(e){setTimeout(checkCanvas,400);}}});})();</script>"""
        } else ""

        val nativePerfStyle = """<style>html,body,canvas{touch-action:none!important;-webkit-user-select:none!important;user-select:none!important;overscroll-behavior:none!important;}</style>"""

        // Import map MUST appear before any <script type="module"> or <link rel="modulepreload">
        val earlyHeadBlock = listOf(nativePerfStyle, importMapTag, sourceGuardCleanupScript)
            .filter { it.isNotBlank() }
            .joinToString("\n  ")
        val lateHeadBlock = listOf(cssTags, preloadTags)
            .filter { it.isNotBlank() }
            .joinToString("\n  ")

        out = when {
            out.contains("<head>", ignoreCase = true) -> {
                val idx = out.indexOf("<head>", ignoreCase = true) + 6
                out.substring(0, idx) + "\n  $earlyHeadBlock\n" + out.substring(idx)
            }
            out.contains("<head ", ignoreCase = true) -> {
                val start = out.indexOf("<head ", ignoreCase = true)
                val close = out.indexOf('>', start)
                if (close > 0) out.substring(0, close + 1) + "\n  $earlyHeadBlock\n" + out.substring(close + 1)
                else "$earlyHeadBlock\n$out"
            }
            else -> "$earlyHeadBlock\n$out"
        }

        if (lateHeadBlock.isNotBlank()) {
            out = if (out.contains("</head>", ignoreCase = true)) {
                val idx = out.indexOf("</head>", ignoreCase = true)
                out.substring(0, idx) + "\n  $lateHeadBlock\n" + out.substring(idx)
            } else {
                "$lateHeadBlock\n$out"
            }
        }
        return out
    }

    private fun buildFallbackIndexHtml(
        title: String,
        importMap: JSONObject,
        extraCssLinks: List<String>,
        preloadModules: List<String>,
        entryJsRel: String
    ): String {
        val cssTags = extraCssLinks.joinToString("\n  ") { """<link rel="stylesheet" href="./$it" />""" }
        val importMapTag = if (importMap.length() > 0) {
            """<script type="importmap">${JSONObject().put("imports", importMap)}</script>"""
        } else ""
        val preloadTags = preloadModules.joinToString("\n  ") { """<link rel="modulepreload" href="$it" />""" }
        return """
            <!DOCTYPE html>
            <html lang="ru">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no, viewport-fit=cover" />
              <title>$title</title>
              <style>html,body{margin:0;width:100%;height:100%;overflow:hidden;background:#080B10;touch-action:none;}</style>
              $importMapTag
              $cssTags
              $preloadTags
            </head>
            <body>
              <script type="module" src="./$entryJsRel"></script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun rewriteImportsAndCollectDeps(
        code: String,
        currentRelPath: String,
        slotDir: File,
        pathAliases: Map<String, String>,
        bareImportsOut: MutableSet<String>,
        cssImportsOut: MutableSet<String>
    ): String {
        val currentDir = File(currentRelPath).parent?.replace(File.separatorChar, '/') ?: ""
        val sb = StringBuilder(code.length + 128)
        val lines = code.lines()

        val cssImportRegex = Regex("""^\s*import\s+["']([^"']+\.(?:css|scss|less))["']\s*;?\s*$""")
        val workerImportRegex = Regex("""^\s*import\s+([A-Za-z_$][A-Za-z0-9_$]*)\s+from\s+["']([^"']+)\?(sharedworker|worker)(?:&[^"']*)?["']\s*;?\s*$""", RegexOption.IGNORE_CASE)
        val rawImportRegex = Regex("""^\s*import\s+([A-Za-z_$][A-Za-z0-9_$]*)\s+from\s+["']([^"']+)\?raw["']\s*;?\s*$""")
        val assetUrlImportRegex = Regex("""^\s*import\s+([A-Za-z_$][A-Za-z0-9_$]*)\s+from\s+["']([^"']+\.(?:png|jpg|jpeg|webp|gif|svg|glb|gltf|mp3|ogg|wav|woff|woff2|ttf|bin)(?:\?url)?)["']\s*;?\s*$""", RegexOption.IGNORE_CASE)
        val jsonImportRegex = Regex("""^\s*import\s+([A-Za-z_$][A-Za-z0-9_$]*)\s+from\s+["']([^"']+\.json)(?:\s*with\s*\{[^}]*\})?["']\s*;?\s*$""")
        val fromSpecRegex = Regex("""(\bfrom\s*|^\s*import\s*|import\s*\(\s*|new\s+URL\s*\(\s*)(["'])([^"']+)(["'])""")

        lines.forEachIndexed { i, line ->
            val cssMatch = cssImportRegex.matchEntire(line)
            val workerMatch = if (cssMatch == null) workerImportRegex.matchEntire(line) else null
            val rawMatch = if (cssMatch == null && workerMatch == null) rawImportRegex.matchEntire(line) else null
            val assetMatch = if (cssMatch == null && workerMatch == null && rawMatch == null) assetUrlImportRegex.matchEntire(line) else null
            val jsonMatch = if (cssMatch == null && workerMatch == null && rawMatch == null && assetMatch == null) jsonImportRegex.matchEntire(line) else null

            when {
                cssMatch != null -> {
                    val resolved = resolveRelPath(currentDir, cssMatch.groupValues[1])
                    cssImportsOut.add(resolved)
                    sb.append("/* css: ").append(resolved).append(" */")
                }
                workerMatch != null -> {
                    val varName = workerMatch.groupValues[1]
                    val rawPath = workerMatch.groupValues[2].substringBefore('?')
                    val kind = workerMatch.groupValues[3]
                    val combined = resolveRelPath(currentDir, rawPath)
                    val resolvedWorker = findActualProjectModuleRel(slotDir, combined) ?: mapToCompiledJsRel(combined, slotDir)
                    val relFromCurrent = makeRelativePath(currentDir, resolvedWorker).let { if (it.startsWith(".")) it else "./$it" }
                    val workerCtor = if (kind.equals("sharedworker", ignoreCase = true)) "SharedWorker" else "Worker"
                    sb.append("const ").append(varName).append(" = function () { return new ").append(workerCtor)
                        .append("(new URL('").append(relFromCurrent).append("', import.meta.url).href, { type: 'module' }); };")
                }
                rawMatch != null -> {
                    val varName = rawMatch.groupValues[1]
                    val resolvedRaw = resolveRelPath(currentDir, rawMatch.groupValues[2]).removePrefix("public/")
                    val relFromCurrent = makeRelativePath(currentDir, resolvedRaw).let { if (it.startsWith(".")) it else "./$it" }
                    sb.append("const ").append(varName).append(" = await (await fetch(new URL('").append(relFromCurrent).append("', import.meta.url).href)).text();")
                }
                assetMatch != null -> {
                    val varName = assetMatch.groupValues[1]
                    val rawPath = assetMatch.groupValues[2].substringBefore('?')
                    val resolvedAsset = resolveRelPath(currentDir, rawPath).removePrefix("public/")
                    val relFromCurrent = makeRelativePath(currentDir, resolvedAsset).let { if (it.startsWith(".")) it else "./$it" }
                    sb.append("const ").append(varName).append(" = new URL('").append(relFromCurrent).append("', import.meta.url).href;")
                }
                jsonMatch != null -> {
                    val varName = jsonMatch.groupValues[1]
                    val resolvedJson = resolveRelPath(currentDir, jsonMatch.groupValues[2]).removePrefix("public/")
                    val relFromCurrent = makeRelativePath(currentDir, resolvedJson).let { if (it.startsWith(".")) it else "./$it" }
                    sb.append("const ").append(varName).append(" = await (await fetch(new URL('").append(relFromCurrent).append("', import.meta.url).href)).json();")
                }
                else -> {
                    val replacedLine = fromSpecRegex.replace(line) { m ->
                        val prefix = m.groupValues[1]
                        val q = m.groupValues[2]
                        val spec = m.groupValues[3]
                        val qEnd = m.groupValues[4]
                        val mappedSpec = resolveJsSpecifier(spec, currentDir, slotDir, pathAliases, bareImportsOut)
                        "$prefix$q$mappedSpec$qEnd"
                    }
                    sb.append(replacedLine)
                }
            }
            if (i < lines.lastIndex) sb.append('\n')
        }
        return sb.toString()
    }

    private fun resolveJsSpecifier(
        spec: String,
        currentDir: String,
        slotDir: File,
        pathAliases: Map<String, String>,
        bareImportsOut: MutableSet<String>
    ): String {
        if (spec.startsWith("http://") || spec.startsWith("https://") || spec.startsWith("data:") || spec.startsWith("blob:")) {
            return spec
        }
        // Check tsconfig path aliases (e.g. `@/core/engine` -> `src/core/engine`)
        for ((prefix, targetPrefix) in pathAliases) {
            if (spec.startsWith(prefix)) {
                val aliased = targetPrefix + spec.removePrefix(prefix)
                val resolvedRel = findActualProjectModuleRel(slotDir, aliased) ?: mapToCompiledJsRel(aliased, slotDir)
                val relFromCurrent = makeRelativePath(currentDir, resolvedRel)
                return if (relFromCurrent.startsWith(".")) relFromCurrent else "./$relFromCurrent"
            }
        }
        if (spec.startsWith("./") || spec.startsWith("../")) {
            val combined = resolveRelPath(currentDir, spec)
            val resolvedFileRel = findActualProjectModuleRel(slotDir, combined) ?: combined
            val relFromCurrent = makeRelativePath(currentDir, resolvedFileRel)
            return if (relFromCurrent.startsWith(".")) relFromCurrent else "./$relFromCurrent"
        }
        if (spec.startsWith("/src/")) {
            val targetRel = mapToCompiledJsRel(spec.trimStart('/'), slotDir)
            val resolvedRel = findActualProjectModuleRel(slotDir, spec.trimStart('/')) ?: targetRel
            val relFromCurrent = makeRelativePath(currentDir, resolvedRel)
            return if (relFromCurrent.startsWith(".")) relFromCurrent else "./$relFromCurrent"
        }
        if (spec.startsWith("/")) {
            return spec
        }
        bareImportsOut.add(spec)
        return spec
    }

    private fun findActualProjectModuleRel(slotDir: File, relNoSlash: String): String? {
        val clean = relNoSlash.trimStart('/')
        val directExts = listOf("", ".js", ".mjs", ".ts", ".jsx", ".tsx")
        for (ext in directExts) {
            val candidate = "$clean$ext"
            if (File(slotDir, candidate).isFile) {
                return mapToCompiledJsRel(candidate, slotDir)
            }
        }
        val indexCandidates = listOf("index.js", "index.mjs", "index.ts", "index.jsx", "index.tsx")
        for (idxName in indexCandidates) {
            val candidate = "$clean/$idxName"
            if (File(slotDir, candidate).isFile) {
                return mapToCompiledJsRel(candidate, slotDir)
            }
        }
        return if (clean.endsWith(".ts") || clean.endsWith(".tsx") || clean.endsWith(".jsx")) {
            mapToCompiledJsRel(clean, slotDir)
        } else if (!clean.contains('.')) {
            "$clean.js"
        } else {
            clean
        }
    }

    private fun resolveRelPath(baseDir: String, rel: String): String {
        val parts = mutableListOf<String>()
        if (baseDir.isNotEmpty()) {
            baseDir.split('/').filter { it.isNotEmpty() }.forEach { parts.add(it) }
        }
        rel.split('/').forEach { seg ->
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun makeRelativePath(fromDir: String, toFile: String): String {
        val fromParts = fromDir.split('/').filter { it.isNotEmpty() }
        val toParts = toFile.split('/').filter { it.isNotEmpty() }
        var common = 0
        while (common < fromParts.size && common < toParts.size && fromParts[common] == toParts[common]) {
            common++
        }
        val ups = List(fromParts.size - common) { ".." }
        val rem = toParts.drop(common)
        val joined = (ups + rem).joinToString("/")
        return if (joined.isEmpty()) "." else joined
    }

    private fun sanitizeVendorFileName(spec: String): String {
        return spec.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".mjs"
    }

    private val vendorIoLock = Any()

    private fun copyFileAtomic(src: File, dst: File, overwrite: Boolean = true) {
        synchronized(vendorIoLock) {
            if (!overwrite && dst.exists() && dst.length() > 0L) return
            dst.parentFile?.mkdirs()
            val tmp = File.createTempFile(".copy_", ".tmp", dst.parentFile)
            try {
                src.inputStream().use { input ->
                    tmp.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                if (dst.exists()) {
                    dst.delete()
                }
                if (!tmp.renameTo(dst)) {
                    src.copyTo(dst, overwrite = true)
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun writeTextAtomic(dst: File, text: String) {
        synchronized(vendorIoLock) {
            dst.parentFile?.mkdirs()
            val tmp = File.createTempFile(".write_", ".tmp", dst.parentFile)
            try {
                tmp.writeText(text, Charsets.UTF_8)
                if (dst.exists()) {
                    dst.delete()
                }
                if (!tmp.renameTo(dst)) {
                    dst.writeText(text, Charsets.UTF_8)
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    private fun collectTransitiveVendorDeps(
        file: File,
        dir: File,
        visited: MutableSet<String> = linkedSetOf()
    ): Boolean {
        if (!file.exists() || file.length() <= 16L) return false
        return try {
            val content = file.readText(Charsets.UTF_8)
            val depRegex = Regex("""\b(?:from|import)\s*(?:\(\s*)?["'](\./|\.\./)([^"']+)["']""")
            for (m in depRegex.findAll(content)) {
                val rel = m.groupValues[1] + m.groupValues[2]
                if (!rel.startsWith("./dep_")) return false
                val depName = rel.removePrefix("./").substringBefore('?').substringBefore('#')
                if (visited.add(depName)) {
                    val depFile = File(dir, depName)
                    if (!collectTransitiveVendorDeps(depFile, dir, visited)) return false
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasAllLocalVendorDeps(file: File, dir: File): Boolean {
        if (!file.exists() || file.length() <= 64L) return false
        return collectTransitiveVendorDeps(file, dir)
    }

    private fun resolveAndBundleVendorSpec(
        spec: String,
        pkgVersions: Map<String, String>,
        vendorDir: File,
        sharedVendorCacheDir: File?
    ): String? {
        val localFileName = sanitizeVendorFileName(spec)
        val outFile = File(vendorDir, localFileName)
        if (hasAllLocalVendorDeps(outFile, vendorDir)) {
            return "vendor/$localFileName"
        }

        val (pkgName, subPath) = splitPackageSpec(spec)
        val rawVer = pkgVersions[pkgName]?.takeIf { it.isNotBlank() && it != "latest" }
        val verSegment = if (rawVer != null) "@$rawVer" else ""
        val sharedKey = sanitizeVendorFileName("${pkgName}${verSegment}/${subPath}")
        val sharedFile = sharedVendorCacheDir?.let { File(it, sharedKey) }

        if (sharedFile != null) {
            val depsToCopy = linkedSetOf<String>()
            val cacheValid = sharedFile.exists() && sharedFile.length() > 64L &&
                collectTransitiveVendorDeps(sharedFile, sharedVendorCacheDir, depsToCopy)
            if (cacheValid) {
                copyFileAtomic(sharedFile, outFile, overwrite = true)
                for (depName in depsToCopy) {
                    val srcDep = File(sharedVendorCacheDir, depName)
                    val destDep = File(vendorDir, depName)
                    if (srcDep.exists()) {
                        copyFileAtomic(srcDep, destDep, overwrite = false)
                    }
                }
                return "vendor/$localFileName"
            }
        }

        val normalizedSub = if (pkgName == "three" && subPath.startsWith("addons/")) {
            "examples/jsm/" + subPath.removePrefix("addons/")
        } else subPath

        val candidates = mutableListOf<String>()
        if (normalizedSub.isEmpty()) {
            if (pkgName == "three") {
                val threeVer = rawVer ?: "0.170.0"
                candidates.add("https://cdn.jsdelivr.net/npm/three@$threeVer/build/three.module.min.js")
                candidates.add("https://cdn.jsdelivr.net/npm/three@$threeVer/build/three.module.js")
            }
            candidates.add("https://esm.sh/$pkgName$verSegment?bundle&target=es2022")
            candidates.add("https://cdn.jsdelivr.net/npm/$pkgName$verSegment/+esm")
        } else {
            val extParam = if (pkgName == "three") "?external=three&target=es2022" else "?bundle&external=$pkgName&target=es2022"
            candidates.add("https://esm.sh/$pkgName$verSegment/$normalizedSub$extParam")
            candidates.add("https://cdn.jsdelivr.net/npm/$pkgName$verSegment/$normalizedSub/+esm")
        }

        for (url in candidates) {
            val fetched = downloadVendorRecursively(url, outFile, vendorDir, sharedVendorCacheDir, depth = 0, pkgName = pkgName)
            if (fetched && hasAllLocalVendorDeps(outFile, vendorDir)) {
                if (sharedFile != null) {
                    try {
                        copyFileAtomic(outFile, sharedFile, overwrite = true)
                    } catch (_: Throwable) {
                    }
                }
                return "vendor/$localFileName"
            }
        }
        return null
    }

    private fun splitPackageSpec(spec: String): Pair<String, String> {
        val parts = spec.split('/')
        return if (spec.startsWith("@") && parts.size >= 2) {
            "${parts[0]}/${parts[1]}" to parts.drop(2).joinToString("/")
        } else {
            parts[0] to parts.drop(1).joinToString("/")
        }
    }

    private fun downloadVendorRecursively(
        urlStr: String,
        targetFile: File,
        vendorDir: File,
        sharedVendorCacheDir: File?,
        depth: Int,
        pkgName: String
    ): Boolean {
        if (depth > 6) return false
        val fetchedPair = fetchTextWithRedirects(urlStr) ?: return false
        val effectiveBaseUrl = fetchedPair.first
        val text = fetchedPair.second
        if (text.isBlank() || text.trimStart().startsWith("<!DOCTYPE html", ignoreCase = true)) {
            return false
        }

        val cdnImportRegex = Regex("""(\b(?:from|import)\s*|import\s*\(\s*)(["'])((?:/|\./|\.\./)[^"']+)(\2)""")
        var rewritten = cdnImportRegex.replace(text) { m ->
            val prefix = m.groupValues[1]
            val q = m.groupValues[2]
            val refPath = m.groupValues[3]
            val resolvedSubUrl = try {
                URL(URL(effectiveBaseUrl), refPath).toString()
            } catch (_: Throwable) {
                ""
            }
            val cleanNoQuery = refPath.substringBefore('?').substringBefore('#')
            val isMainThreeAlias = pkgName == "three" && (
                (refPath.contains("/three@") && cleanNoQuery.endsWith("/three.mjs")) ||
                    cleanNoQuery.endsWith("/three.module.js") ||
                    cleanNoQuery.endsWith("/three.module.min.js")
                )
            if (isMainThreeAlias) {
                "$prefix${q}three$q"
            } else if (resolvedSubUrl.isNotEmpty() && (cleanNoQuery.endsWith(".mjs") || cleanNoQuery.endsWith(".js") || cleanNoQuery.endsWith("+esm"))) {
                val urlHash = Integer.toHexString(resolvedSubUrl.hashCode())
                val tail = cleanNoQuery.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(44)
                val subFileName = "dep_${urlHash}_${tail}".let { if (it.endsWith(".js") || it.endsWith(".mjs")) it else "$it.mjs" }
                val subOut = File(vendorDir, subFileName)
                if (!subOut.exists()) {
                    val sharedSub = sharedVendorCacheDir?.let { File(it, subFileName) }
                    if (sharedSub != null && sharedSub.exists() && sharedSub.length() > 16L && hasAllLocalVendorDeps(sharedSub, sharedVendorCacheDir)) {
                        copyFileAtomic(sharedSub, subOut, overwrite = false)
                    } else {
                        val ok = downloadVendorRecursively(resolvedSubUrl, subOut, vendorDir, sharedVendorCacheDir, depth + 1, pkgName)
                        if (ok && sharedSub != null) {
                            try { copyFileAtomic(subOut, sharedSub, overwrite = false) } catch (_: Throwable) {}
                        }
                    }
                }
                if (subOut.exists()) "$prefix$q./$subFileName$q" else m.value
            } else {
                m.value
            }
        }

        if (pkgName == "three") {
            rewritten = rewritten.replace(Regex("""["']/npm/three@[^"']+/\+esm["']"""), "\"three\"")
        }

        writeTextAtomic(targetFile, rewritten)
        return true
    }

    private fun fetchTextWithRedirects(startUrl: String): Pair<String, String>? {
        var current = startUrl
        for (hop in 0..4) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 15000
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "Mozilla/5.0 Cowball27-Android")
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    return current to body
                }
                return null
            } catch (_: Throwable) {
                return null
            } finally {
                try { conn?.disconnect() } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun computeDirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach { if (it.isFile) sum += it.length() }
        return sum
    }

    // ==================== Lightweight Token-Aware TypeScript -> JS ES Module Compiler ====================

    private enum class TokKind {
        WS, COMMENT, STRING, TEMPLATE, IDENT, NUMBER, PUNCT
    }

    private data class Tok(val kind: TokKind, val text: String)

    private val REGEX_PREFIX_KEYWORDS = setOf(
        "return", "throw", "typeof", "void", "delete", "await", "yield",
        "in", "of", "instanceof", "case", "else", "do", "new", "export", "default"
    )

    private fun tokenize(src: String): MutableList<Tok> {
        val tokens = mutableListOf<Tok>()
        val n = src.length
        var i = 0

        fun prevSignificant(): Tok? {
            for (k in tokens.indices.reversed()) {
                val t = tokens[k]
                if (t.kind != TokKind.WS && t.kind != TokKind.COMMENT) return t
            }
            return null
        }

        fun canStartRegex(): Boolean {
            val prev = prevSignificant() ?: return true
            return when (prev.kind) {
                TokKind.PUNCT -> prev.text !in setOf(")", "]", "}", "++", "--")
                TokKind.IDENT -> prev.text in REGEX_PREFIX_KEYWORDS
                TokKind.NUMBER, TokKind.STRING, TokKind.TEMPLATE -> false
                else -> true
            }
        }

        while (i < n) {
            val c = src[i]
            when {
                c.isWhitespace() -> {
                    val start = i
                    while (i < n && src[i].isWhitespace()) i++
                    tokens.add(Tok(TokKind.WS, src.substring(start, i)))
                }
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    val start = i
                    i += 2
                    while (i < n && src[i] != '\n') i++
                    tokens.add(Tok(TokKind.COMMENT, src.substring(start, i)))
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    val start = i
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                    tokens.add(Tok(TokKind.COMMENT, src.substring(start, i)))
                }
                c == '\'' || c == '"' -> {
                    val q = c
                    val start = i
                    i++
                    while (i < n) {
                        if (src[i] == '\\') {
                            i += 2
                        } else if (src[i] == q) {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    tokens.add(Tok(TokKind.STRING, src.substring(start, i.coerceAtMost(n))))
                }
                c == '`' -> {
                    val start = i
                    i++
                    var braceDepth = 0
                    while (i < n) {
                        val ch = src[i]
                        if (ch == '\\') {
                            i += 2
                        } else if (ch == '$' && i + 1 < n && src[i + 1] == '{') {
                            braceDepth++
                            i += 2
                        } else if (braceDepth > 0) {
                            if (ch == '\'' || ch == '"') {
                                val iq = ch
                                i++
                                while (i < n) {
                                    if (src[i] == '\\') i += 2
                                    else if (src[i] == iq) { i++; break }
                                    else i++
                                }
                            } else {
                                if (ch == '{') braceDepth++
                                else if (ch == '}') braceDepth--
                                i++
                            }
                        } else if (ch == '`') {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    tokens.add(Tok(TokKind.TEMPLATE, src.substring(start, i.coerceAtMost(n))))
                }
                c == '/' && canStartRegex() -> {
                    val start = i
                    i++
                    var inClass = false
                    while (i < n) {
                        val ch = src[i]
                        if (ch == '\\') {
                            i += 2
                        } else if (ch == '[') {
                            inClass = true
                            i++
                        } else if (ch == ']' && inClass) {
                            inClass = false
                            i++
                        } else if (ch == '/' && !inClass) {
                            i++
                            while (i < n && src[i].isLetter()) i++
                            break
                        } else if (ch == '\n') {
                            break
                        } else {
                            i++
                        }
                    }
                    tokens.add(Tok(TokKind.STRING, src.substring(start, i.coerceAtMost(n))))
                }
                c.isLetter() || c == '_' || c == '$' -> {
                    val start = i
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '$')) i++
                    tokens.add(Tok(TokKind.IDENT, src.substring(start, i)))
                }
                c.isDigit() -> {
                    val start = i
                    if (c == '0' && i + 1 < n && src[i + 1] in charArrayOf('x', 'X', 'b', 'B', 'o', 'O')) {
                        i += 2
                        while (i < n && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    } else {
                        while (i < n && (src[i].isDigit() || src[i] == '_' || src[i] == '.')) i++
                        if (i < n && (src[i] == 'e' || src[i] == 'E')) {
                            i++
                            if (i < n && (src[i] == '+' || src[i] == '-')) i++
                            while (i < n && (src[i].isDigit() || src[i] == '_')) i++
                        }
                        if (i < n && src[i] == 'n') i++
                    }
                    tokens.add(Tok(TokKind.NUMBER, src.substring(start, i)))
                }
                else -> {
                    val three = if (i + 3 <= n) src.substring(i, i + 3) else ""
                    val two = if (i + 2 <= n) src.substring(i, i + 2) else ""
                    val punct = when {
                        three in setOf("===", "!==", ">>>", "...") -> { i += 3; three }
                        two in setOf("=>", "?.", "==", "!=", "<=", ">=", "&&", "||", "??", "++", "--", "+=", "-=", "*=", "/=", "**", "<<", ">>") -> { i += 2; two }
                        else -> { i++; c.toString() }
                    }
                    tokens.add(Tok(TokKind.PUNCT, punct))
                }
            }
        }
        return tokens
    }

    fun transpileTsToJs(source: String, isTsx: Boolean = false): String {
        val tokens = tokenize(source)
        val removed = BooleanArray(tokens.size)
        val ctorInjections = mutableMapOf<Int, MutableList<String>>()

        fun nextSig(idx: Int): Int {
            var k = idx + 1
            while (k < tokens.size && (removed[k] || tokens[k].kind == TokKind.WS || tokens[k].kind == TokKind.COMMENT)) k++
            return if (k < tokens.size) k else -1
        }

        fun prevSig(idx: Int): Int {
            var k = idx - 1
            while (k >= 0 && (removed[k] || tokens[k].kind == TokKind.WS || tokens[k].kind == TokKind.COMMENT)) k--
            return k
        }

        fun markRemoved(from: Int, toInclusive: Int) {
            for (k in from..toInclusive.coerceAtMost(tokens.lastIndex)) {
                if (tokens[k].kind == TokKind.WS && tokens[k].text.contains('\n')) {
                    val nls = tokens[k].text.count { it == '\n' }
                    tokens[k] = Tok(TokKind.WS, "\n".repeat(nls))
                } else {
                    removed[k] = true
                }
            }
        }

        fun findMatchingBrace(openIdx: Int, openCh: String = "{", closeCh: String = "}"): Int {
            var depth = 0
            var k = openIdx
            while (k < tokens.size) {
                if (!removed[k] && tokens[k].kind == TokKind.PUNCT) {
                    if (tokens[k].text == openCh) depth++
                    else if (tokens[k].text == closeCh) {
                        depth--
                        if (depth == 0) return k
                    }
                }
                k++
            }
            return tokens.lastIndex
        }

        fun hasNewlineBetween(a: Int, b: Int): Boolean {
            for (k in (a + 1) until b) {
                if (tokens[k].kind == TokKind.WS && tokens[k].text.contains('\n')) return true
            }
            return false
        }

        // Pass 1: Remove `interface`, `type`, `declare`, `import type`, `export type`, transform `enum`
        var i = 0
        var braceDepth = 0
        while (i < tokens.size) {
            if (removed[i]) { i++; continue }
            val t = tokens[i]
            if (t.kind == TokKind.PUNCT) {
                if (t.text == "{") braceDepth++
                else if (t.text == "}") braceDepth = (braceDepth - 1).coerceAtLeast(0)
                i++; continue
            }

            if (t.kind == TokKind.IDENT && braceDepth == 0) {
                val p = prevSig(i)
                val isExported = p >= 0 && tokens[p].text == "export"
                val stmtStart = if (isExported) p else i

                if (t.text == "interface" && !isPropertyAccessOrKey(tokens, prevSig(i), nextSig(i))) {
                    val n1 = nextSig(i)
                    if (n1 >= 0 && tokens[n1].kind == TokKind.IDENT) {
                        var k = n1
                        var angle = 0
                        while (k < tokens.size) {
                            val txt = tokens[k].text
                            if (tokens[k].kind == TokKind.PUNCT) {
                                when (txt) {
                                    "<" -> angle++
                                    ">" -> angle = (angle - 1).coerceAtLeast(0)
                                    ">>" -> angle = (angle - 2).coerceAtLeast(0)
                                    ">>>" -> angle = (angle - 3).coerceAtLeast(0)
                                    "{" -> if (angle == 0) break
                                }
                            }
                            k++
                        }
                        if (k < tokens.size) {
                            val endBrace = findMatchingBrace(k)
                            markRemoved(stmtStart, endBrace)
                            i = endBrace + 1
                            continue
                        }
                    }
                }

                if (t.text == "type" && !isPropertyAccessOrKey(tokens, prevSig(i), nextSig(i))) {
                    val n1 = nextSig(i)
                    val n2 = if (n1 >= 0) nextSig(n1) else -1
                    if (n1 >= 0 && tokens[n1].kind == TokKind.IDENT && n2 >= 0 && tokens[n2].text in setOf("=", "<")) {
                        val end = scanTypeStatementEnd(tokens, n2)
                        markRemoved(stmtStart, end)
                        i = end + 1
                        continue
                    }
                    if (isExported && n1 >= 0 && tokens[n1].text == "*") {
                        var k = n1
                        while (k < tokens.size && tokens[k].kind != TokKind.STRING && tokens[k].text != ";") k++
                        if (k < tokens.size && tokens[k].kind == TokKind.STRING) {
                            val semi = nextSig(k)
                            if (semi >= 0 && tokens[semi].text == ";") k = semi
                        }
                        markRemoved(stmtStart, k)
                        i = k + 1
                        continue
                    }
                    if (isExported && n1 >= 0 && tokens[n1].text == "{") {
                        val closeB = findMatchingBrace(n1)
                        var end = closeB
                        val after = nextSig(closeB)
                        if (after >= 0 && tokens[after].text == "from") {
                            val strIdx = nextSig(after)
                            if (strIdx >= 0) {
                                end = strIdx
                                val semi = nextSig(strIdx)
                                if (semi >= 0 && tokens[semi].text == ";") end = semi
                            }
                        } else if (after >= 0 && tokens[after].text == ";") {
                            end = after
                        }
                        markRemoved(stmtStart, end)
                        i = end + 1
                        continue
                    }
                }

                if (t.text == "declare") {
                    val n1 = nextSig(i)
                    if (n1 >= 0 && tokens[n1].kind == TokKind.IDENT) {
                        var k = n1
                        var d = 0
                        while (k < tokens.size) {
                            if (tokens[k].kind == TokKind.PUNCT) {
                                when (tokens[k].text) {
                                    "{", "(", "[" -> d++
                                    "}" -> {
                                        d--
                                        if (d <= 0) break
                                    }
                                    ")", "]" -> d = (d - 1).coerceAtLeast(0)
                                    ";" -> if (d == 0) break
                                }
                            }
                            k++
                        }
                        markRemoved(stmtStart, k)
                        i = k + 1
                        continue
                    }
                }

                if (t.text == "import" || t.text == "export") {
                    val n1 = nextSig(i)
                    if (t.text == "import" && n1 >= 0 && tokens[n1].text == "type") {
                        var k = n1
                        while (k < tokens.size) {
                            if (tokens[k].kind == TokKind.PUNCT && tokens[k].text == ";") break
                            if (tokens[k].kind == TokKind.STRING) {
                                val semi = nextSig(k)
                                k = if (semi >= 0 && tokens[semi].text == ";") semi else k
                                break
                            }
                            k++
                        }
                        markRemoved(i, k)
                        i = k + 1
                        continue
                    } else if (n1 >= 0) {
                        var k = n1
                        var braceIdx = -1
                        while (k < tokens.size && tokens[k].text != ";" && tokens[k].kind != TokKind.STRING) {
                            if (tokens[k].text == "{") { braceIdx = k; break }
                            if (tokens[k].text in setOf("function", "class", "const", "let", "var", "default", "enum", "interface", "type", "async")) break
                            k++
                        }
                        if (braceIdx >= 0) {
                            val closeB = findMatchingBrace(braceIdx)
                            var m = braceIdx + 1
                            var keptCount = 0
                            while (m < closeB) {
                                if (!removed[m] && tokens[m].kind == TokKind.IDENT && tokens[m].text == "type") {
                                    val nextId = nextSig(m)
                                    if (nextId in (m + 1) until closeB && tokens[nextId].kind == TokKind.IDENT) {
                                        var specEnd = nextId
                                        val maybeAs = nextSig(nextId)
                                        if (maybeAs in (nextId + 1) until closeB && tokens[maybeAs].text == "as") {
                                            val aliasIdx = nextSig(maybeAs)
                                            if (aliasIdx in (maybeAs + 1) until closeB) specEnd = aliasIdx
                                        }
                                        val commaAfter = nextSig(specEnd)
                                        if (commaAfter in (specEnd + 1) until closeB && tokens[commaAfter].text == ",") {
                                            markRemoved(m, commaAfter)
                                            m = commaAfter + 1
                                        } else {
                                            val commaBefore = prevSig(m)
                                            val startRm = if (commaBefore > braceIdx && tokens[commaBefore].text == ",") commaBefore else m
                                            markRemoved(startRm, specEnd)
                                            m = specEnd + 1
                                        }
                                        continue
                                    }
                                }
                                if (!removed[m] && tokens[m].kind == TokKind.IDENT) keptCount++
                                m++
                            }
                            if (keptCount == 0 && tokens[n1].text == "{") {
                                var end = closeB
                                val after = nextSig(closeB)
                                if (after >= 0 && tokens[after].text == "from") {
                                    val strIdx = nextSig(after)
                                    if (strIdx >= 0) {
                                        val semi = nextSig(strIdx)
                                        end = if (semi >= 0 && tokens[semi].text == ";") semi else strIdx
                                    }
                                } else if (after >= 0 && tokens[after].text == ";") {
                                    end = after
                                }
                                markRemoved(i, end)
                                i = end + 1
                                continue
                            }
                        }
                    }
                }

                if (t.text == "enum" && !isPropertyAccessOrKey(tokens, prevSig(i), nextSig(i))) {
                    val prevConst = prevSig(i)
                    val isConstEnum = prevConst >= 0 && tokens[prevConst].text == "const"
                    val enumStart = if (isConstEnum) prevConst else i
                    val nameIdx = nextSig(i)
                    val openIdx = if (nameIdx >= 0) nextSig(nameIdx) else -1
                    if (nameIdx >= 0 && openIdx >= 0 && tokens[openIdx].text == "{") {
                        val closeIdx = findMatchingBrace(openIdx)
                        val enumName = tokens[nameIdx].text
                        val bodyPairs = buildEnumObjectLiteral(tokens, openIdx + 1, closeIdx)
                        tokens[enumStart] = Tok(TokKind.IDENT, "const $enumName = { $bodyPairs }")
                        markRemoved(enumStart + 1, closeIdx)
                        i = closeIdx + 1
                        continue
                    }
                }
            }
            i++
        }

        // Pass 2: Track scopes (including braceDepth at fn param entry!), strip generics, modifiers, `implements`, types, `!`
        val classBodyBraceStack = mutableListOf<Int>()
        braceDepth = 0
        var parenDepth = 0
        var bracketDepth = 0
        val ternaryStack = mutableListOf<Triple<Int, Int, Int>>()
        val fnParamBraceByParen = mutableMapOf<Int, Int>()

        i = 0
        while (i < tokens.size) {
            if (removed[i]) { i++; continue }
            val t = tokens[i]

            if (t.kind == TokKind.PUNCT) {
                when (t.text) {
                    "{" -> {
                        braceDepth++
                        if (isClassHeaderBeforeBrace(tokens, i)) {
                            classBodyBraceStack.add(braceDepth)
                        }
                    }
                    "}" -> {
                        if (classBodyBraceStack.isNotEmpty() && classBodyBraceStack.last() == braceDepth) {
                            classBodyBraceStack.removeAt(classBodyBraceStack.lastIndex)
                        }
                        braceDepth = (braceDepth - 1).coerceAtLeast(0)
                    }
                    "[" -> bracketDepth++
                    "]" -> bracketDepth = (bracketDepth - 1).coerceAtLeast(0)
                    "(" -> {
                        val hasOuterTernary = ternaryStack.any {
                            it.first == parenDepth && it.second == braceDepth && it.third == bracketDepth
                        }
                        parenDepth++
                        if (isFunctionParamParenOpen(tokens, i, hasOuterTernary, ::prevSig, ::nextSig, ::findMatchingBrace)) {
                            fnParamBraceByParen[parenDepth] = braceDepth
                        }
                    }
                    ")" -> {
                        val wasFnParen = fnParamBraceByParen.remove(parenDepth) != null
                        parenDepth = (parenDepth - 1).coerceAtLeast(0)
                        if (wasFnParen) {
                            var hadReturnType = false
                            val n1 = nextSig(i)
                            if (n1 >= 0 && tokens[n1].text == ":") {
                                val typeEnd = scanReturnTypeEnd(tokens, n1, ::findMatchingBrace)
                                if (typeEnd > n1) {
                                    markRemoved(n1, typeEnd)
                                    hadReturnType = true
                                }
                            }
                            val afterRet = nextSig(i)
                            val inClassDecl = classBodyBraceStack.isNotEmpty() && classBodyBraceStack.last() == braceDepth && parenDepth == 0
                            if (afterRet >= 0 && tokens[afterRet].text == ";") {
                                val openP = findMatchingBraceRev(tokens, i, "(", ")")
                                val isFnDecl = openP > 0 && hasPrecedingKeywordOnStmt(tokens, openP, setOf("function"))
                                val isCtorOrMethodOverload = inClassDecl && (hadReturnType || hasPrecedingKeywordOnStmt(tokens, openP, setOf("constructor")))
                                if (isFnDecl || isCtorOrMethodOverload) {
                                    val declStart = findStatementStart(tokens, openP, ::prevSig)
                                    markRemoved(declStart, afterRet)
                                    i = afterRet + 1
                                    continue
                                }
                            }
                        }
                    }
                    "?" -> {
                        val n1 = nextSig(i)
                        val inFnParams = fnParamBraceByParen[parenDepth] == braceDepth
                        val inClassField = classBodyBraceStack.isNotEmpty() && classBodyBraceStack.last() == braceDepth && parenDepth == 0
                        if (inFnParams && n1 >= 0 && tokens[n1].text in setOf(":", ",", ")", "=")) {
                            removed[i] = true
                        } else if (inClassField && n1 >= 0 && tokens[n1].text in setOf(":", ";", "=")) {
                            removed[i] = true
                        } else {
                            ternaryStack.add(Triple(parenDepth, braceDepth, bracketDepth))
                        }
                    }
                    ":" -> {
                        val curScope = Triple(parenDepth, braceDepth, bracketDepth)
                        val matchesTernary = ternaryStack.isNotEmpty() && ternaryStack.last() == curScope
                        if (matchesTernary) {
                            ternaryStack.removeAt(ternaryStack.lastIndex)
                        } else {
                            val inFnParams = fnParamBraceByParen[parenDepth] == braceDepth
                            val inClassField = classBodyBraceStack.isNotEmpty() && classBodyBraceStack.last() == braceDepth && parenDepth == 0
                            val prev = prevSig(i)
                            val isCatchVar = parenDepth > 0 && prev >= 0 && tokens[prev].kind == TokKind.IDENT &&
                                prevSig(prev).let { pp -> pp >= 0 && tokens[pp].text == "(" && prevSig(pp).let { pc -> pc >= 0 && tokens[pc].text == "catch" } }
                            if (inFnParams || inClassField || isCatchVar) {
                                val typeEnd = scanAnnotationEnd(tokens, i, stopAtNewline = inClassField)
                                if (typeEnd >= i) {
                                    markRemoved(i, typeEnd)
                                    i = typeEnd + 1
                                    continue
                                }
                            }
                        }
                    }
                    "!" -> {
                        val p = prevSig(i)
                        val n = nextSig(i)
                        val prevIsExprEnd = p >= 0 && (
                            (tokens[p].kind == TokKind.IDENT && tokens[p].text !in REGEX_PREFIX_KEYWORDS) ||
                                tokens[p].text in setOf(")", "]", "this", "super")
                            )
                        val nextIsPostfix = n >= 0 && tokens[n].text in setOf(".", "?.", "[", "(", ",", ";", ")", "]", ":", "?", "+", "-", "*", "/", ">", "<", ">=", "<=", "=", "==", "===", "!=", "!==", "&&", "||", "??") ||
                            (n >= 0 && hasNewlineBetween(i, n))
                        if (prevIsExprEnd && nextIsPostfix && (n < 0 || tokens[n].text != "=")) {
                            removed[i] = true
                        }
                    }
                    "<" -> {
                        if (looksLikeGenericTypeArgs(tokens, i, isTsx, ::prevSig, ::nextSig, ::findMatchingBrace)) {
                            val endGt = findMatchingAngle(tokens, i)
                            if (endGt > i) {
                                markRemoved(i, endGt)
                                i = endGt + 1
                                continue
                            }
                        }
                    }
                }
            } else if (t.kind == TokKind.IDENT) {
                val p = prevSig(i)
                val n = nextSig(i)

                if (t.text == "implements" && parenDepth == 0 && p >= 0 && tokens[p].kind != TokKind.PUNCT) {
                    var k = i
                    while (k < tokens.size && tokens[k].text != "{") k++
                    if (k > i && k < tokens.size) {
                        markRemoved(i, k - 1)
                        i = k
                        continue
                    }
                }

                if (t.text == "declare" &&
                    classBodyBraceStack.isNotEmpty() && classBodyBraceStack.last() == braceDepth && parenDepth == 0 &&
                    !isPropertyAccessOrKey(tokens, p, n)
                ) {
                    var k = i
                    var d = 0
                    while (k < tokens.size) {
                        if (tokens[k].kind == TokKind.PUNCT) {
                            when (tokens[k].text) {
                                "{", "(", "[" -> d++
                                "}", ")", "]" -> d = (d - 1).coerceAtLeast(0)
                                ";" -> if (d == 0) break
                            }
                        } else if (tokens[k].kind == TokKind.WS && tokens[k].text.contains('\n') && d == 0) {
                            k--
                            break
                        }
                        k++
                    }
                    markRemoved(i, k)
                    i = k + 1
                    continue
                }

                if (t.text == "abstract" &&
                    classBodyBraceStack.isNotEmpty() && classBodyBraceStack.last() == braceDepth && parenDepth == 0 &&
                    n >= 0 && tokens[n].text != "class" && !isPropertyAccessOrKey(tokens, p, n)
                ) {
                    var k = n
                    var d = 0
                    var foundSemi = -1
                    while (k < tokens.size) {
                        val txt = tokens[k].text
                        if (tokens[k].kind == TokKind.PUNCT) {
                            when (txt) {
                                "(" -> d++
                                ")" -> d = (d - 1).coerceAtLeast(0)
                                "{" -> if (d == 0) break
                                ";" -> if (d == 0) { foundSemi = k; break }
                            }
                        }
                        k++
                    }
                    if (foundSemi > i) {
                        markRemoved(i, foundSemi)
                        i = foundSemi + 1
                        continue
                    }
                }

                if (t.text in setOf("public", "private", "protected", "readonly", "override", "abstract") &&
                    !isPropertyAccessOrKey(tokens, p, n) &&
                    n >= 0 && (tokens[n].kind == TokKind.IDENT || tokens[n].text in setOf("[", "{"))
                ) {
                    val inClassHeader = classBodyBraceStack.isNotEmpty() && classBodyBraceStack.last() == braceDepth && parenDepth == 0
                    val inFnParam = fnParamBraceByParen[parenDepth] == braceDepth
                    if (inClassHeader || inFnParam || (t.text == "abstract" && tokens[n].text == "class")) {
                        if (inFnParam && t.text in setOf("public", "private", "protected", "readonly")) {
                            val paramIdentIdx = findParamIdentAfterModifiers(tokens, i)
                            if (paramIdentIdx >= 0) {
                                val paramName = tokens[paramIdentIdx].text
                                findEnclosingCtorBodyOpen(tokens, i)?.let { bodyOpenIdx ->
                                    ctorInjections.getOrPut(bodyOpenIdx) { mutableListOf() }.add(paramName)
                                }
                            }
                        }
                        removed[i] = true
                        i++
                        continue
                    }
                }

                if (t.text in setOf("const", "let", "var") && !isPropertyAccessOrKey(tokens, p, n)) {
                    var k = n
                    if (k >= 0) {
                        if (tokens[k].text == "{" || tokens[k].text == "[") {
                            k = findMatchingBrace(k, tokens[k].text, if (tokens[k].text == "{") "}" else "]")
                            k = nextSig(k)
                        } else if (tokens[k].kind == TokKind.IDENT) {
                            val afterName = nextSig(k)
                            if (afterName >= 0 && tokens[afterName].text == "!") {
                                removed[afterName] = true
                                k = nextSig(afterName)
                            } else {
                                k = afterName
                            }
                        } else k = -1
                        if (k >= 0 && tokens[k].text == ":") {
                            val typeEnd = scanAnnotationEnd(tokens, k, stopAtNewline = true)
                            if (typeEnd >= k) markRemoved(k, typeEnd)
                        }
                    }
                }

                if ((t.text == "as" || t.text == "satisfies") &&
                    !isInsideImportOrExportBraces(tokens, i) &&
                    !isPropertyAccessOrKey(tokens, p, n) &&
                    p >= 0 && tokens[p].text !in setOf("*", ",", "{", "(", "import", "export")
                ) {
                    val prevIsValueEnd = (
                        (tokens[p].kind == TokKind.IDENT && tokens[p].text !in setOf(
                            "const", "let", "var", "return", "throw", "typeof", "void", "delete",
                            "in", "of", "instanceof", "else", "case", "do", "new", "await", "yield",
                            "import", "export", "function", "class", "if", "while", "for", "switch"
                        )) ||
                            tokens[p].kind in setOf(TokKind.NUMBER, TokKind.STRING, TokKind.TEMPLATE) ||
                            tokens[p].text in setOf(")", "]", "}", "this", "super", "true", "false", "null")
                        )
                    val nextCanStartType = n >= 0 && (
                        tokens[n].kind in setOf(TokKind.IDENT, TokKind.STRING, TokKind.NUMBER) ||
                            tokens[n].text in setOf("{", "[", "(", "const")
                        )
                    if (prevIsValueEnd && nextCanStartType) {
                        val typeEnd = scanAsTypeEnd(tokens, i, ::findMatchingBrace)
                        if (typeEnd >= i) {
                            markRemoved(i, typeEnd)
                            i = typeEnd + 1
                            continue
                        }
                    }
                }
            }
            i++
        }

        val sb = StringBuilder(source.length)
        for (idx in tokens.indices) {
            if (!removed[idx]) {
                val txt = tokens[idx].text
                if (tokens[idx].kind == TokKind.TEMPLATE && txt.contains("\${")) {
                    sb.append(transpileTemplateInterpolations(txt, isTsx))
                } else {
                    sb.append(txt)
                }
                val injects = ctorInjections[idx]
                if (!injects.isNullOrEmpty()) {
                    val endScan = (idx + 45).coerceAtMost(tokens.size)
                    val tailSb = StringBuilder()
                    for (tIdx in (idx + 1) until endScan) {
                        if (!removed[tIdx]) tailSb.append(tokens[tIdx].text)
                    }
                    if (!tailSb.toString().contains("super(")) {
                        sb.append(' ').append(injects.distinct().joinToString(" ") { "this.$it = $it;" })
                    }
                }
            }
        }
        var result = sb.toString()

        if (ctorInjections.isNotEmpty()) {
            ctorInjections.values.flatten().distinct().takeIf { it.isNotEmpty() }?.let { propNames ->
                val injCode = propNames.joinToString(" ") { "this.$it = $it;" }
                val ctorHead = Regex("""constructor\s*\([^)]*\)\s*\{""")
                val insertions = mutableListOf<Pair<Int, String>>()
                for (m in ctorHead.findAll(result)) {
                    val afterOpenIdx = m.range.last + 1
                    val scanLimit = (afterOpenIdx + 450).coerceAtMost(result.length)
                    val slice = result.substring(afterOpenIdx, scanLimit)
                    val superMatch = Regex("""\bsuper\s*\(""").find(slice) ?: continue
                    var depth = 1
                    var pos = superMatch.range.last + 1
                    while (pos < slice.length && depth > 0) {
                        when (slice[pos]) {
                            '(' -> depth++
                            ')' -> depth--
                            '\'', '"', '`' -> {
                                val q = slice[pos++]
                                while (pos < slice.length && slice[pos] != q) {
                                    if (slice[pos] == '\\') pos++
                                    pos++
                                }
                            }
                        }
                        pos++
                    }
                    if (depth == 0) {
                        var endSuper = afterOpenIdx + pos
                        while (endSuper < result.length && result[endSuper] == ' ') endSuper++
                        val hasSemi = endSuper < result.length && result[endSuper] == ';'
                        if (hasSemi) endSuper++
                        val alreadyHas = propNames.all { slice.contains("this.$it =") }
                        if (!alreadyHas) {
                            val sep = if (hasSemi) " " else "; "
                            insertions.add(endSuper to "$sep$injCode")
                        }
                    }
                }
                if (insertions.isNotEmpty()) {
                    val outSb = StringBuilder(result)
                    for ((offset, codeToInsert) in insertions.sortedByDescending { it.first }) {
                        outSb.insert(offset, codeToInsert)
                    }
                    result = outSb.toString()
                }
            }
        }
        return result
    }

    private fun isPropertyAccessOrKey(tokens: List<Tok>, prev: Int, next: Int): Boolean {
        if (prev >= 0 && tokens[prev].text in setOf(".", "?.")) return true
        if (next >= 0 && tokens[next].text in setOf(":", "(")) return true
        return false
    }

    private fun isInsideImportOrExportBraces(tokens: List<Tok>, idx: Int): Boolean {
        var d = 0
        var k = idx - 1
        while (k >= 0 && k > idx - 400) {
            if (tokens[k].text == "}") d++
            else if (tokens[k].text == "{") {
                if (d == 0) {
                    var p = k - 1
                    while (p >= 0 && tokens[p].kind in setOf(TokKind.WS, TokKind.COMMENT)) p--
                    if (p >= 0 && tokens[p].text in setOf("import", "export")) return true
                    return false
                }
                d--
            } else if (tokens[k].text == ";" || tokens[k].text == "=") {
                return false
            }
            k--
        }
        return false
    }

    private fun scanTypeStatementEnd(tokens: List<Tok>, startIdx: Int): Int {
        var k = startIdx
        var depth = 0
        var angle = 0
        while (k < tokens.size) {
            val t = tokens[k]
            if (t.kind == TokKind.PUNCT) {
                when (t.text) {
                    "{", "(", "[" -> depth++
                    "}", ")", "]" -> depth = (depth - 1).coerceAtLeast(0)
                    "<" -> angle++
                    ">" -> angle = (angle - 1).coerceAtLeast(0)
                    ">>" -> angle = (angle - 2).coerceAtLeast(0)
                    ">>>" -> angle = (angle - 3).coerceAtLeast(0)
                    ";" -> if (depth == 0 && angle == 0) return k
                }
            } else if (t.kind == TokKind.WS && t.text.contains('\n') && depth == 0 && angle == 0) {
                var n = k + 1
                while (n < tokens.size && tokens[n].kind in setOf(TokKind.WS, TokKind.COMMENT)) n++
                if (n < tokens.size && tokens[n].text !in setOf("|", "&", "=", "{")) {
                    return k - 1
                }
            }
            k++
        }
        return tokens.lastIndex
    }

    private fun buildEnumObjectLiteral(tokens: List<Tok>, from: Int, to: Int): String {
        val parts = mutableListOf<String>()
        var autoNum = 0
        var k = from
        while (k < to) {
            while (k < to && tokens[k].kind != TokKind.IDENT) k++
            if (k >= to) break
            val key = tokens[k].text
            k++
            while (k < to && tokens[k].kind in setOf(TokKind.WS, TokKind.COMMENT)) k++
            if (k < to && tokens[k].text == "=") {
                k++
                val expr = StringBuilder()
                while (k < to && tokens[k].text != ",") {
                    if (tokens[k].kind != TokKind.COMMENT) expr.append(tokens[k].text)
                    k++
                }
                val v = expr.toString().trim()
                v.toIntOrNull()?.let { autoNum = it + 1 }
                parts.add("$key: $v")
            } else {
                parts.add("$key: ${autoNum++}")
            }
            if (k < to && tokens[k].text == ",") k++
        }
        return parts.joinToString(", ")
    }

    private fun isClassHeaderBeforeBrace(tokens: List<Tok>, braceIdx: Int): Boolean {
        var k = braceIdx - 1
        var paren = 0
        while (k >= 0 && k > braceIdx - 120) {
            val txt = tokens[k].text
            if (txt == ")") paren++
            else if (txt == "(") {
                if (paren == 0) return false
                paren--
            } else if (txt in setOf(";", "{", "}")) {
                return false
            } else if (tokens[k].kind == TokKind.IDENT && txt == "class" && paren == 0) {
                return true
            }
            k--
        }
        return false
    }

    private fun transpileTemplateInterpolations(tpl: String, isTsx: Boolean): String {
        if (tpl.length < 2 || !tpl.contains("\${")) return tpl
        val sb = StringBuilder(tpl.length)
        var k = 0
        val n = tpl.length
        while (k < n) {
            val ch = tpl[k]
            if (ch == '\\' && k + 1 < n) {
                sb.append(tpl, k, k + 2)
                k += 2
                continue
            }
            if (ch == '$' && k + 1 < n && tpl[k + 1] == '{' && k > 0 && k < n - 1) {
                val exprStart = k + 2
                var p = exprStart
                var braceDepth = 1
                while (p < n && braceDepth > 0) {
                    val c = tpl[p]
                    when {
                        c == '\\' && p + 1 < n -> p += 2
                        c == '\'' || c == '"' -> {
                            p++
                            while (p < n) {
                                if (tpl[p] == '\\') p += 2
                                else if (tpl[p] == c) { p++; break }
                                else p++
                            }
                        }
                        c == '`' -> {
                            p++
                            var innerBrace = 0
                            while (p < n) {
                                val ic = tpl[p]
                                if (ic == '\\') p += 2
                                else if (ic == '$' && p + 1 < n && tpl[p + 1] == '{') { innerBrace++; p += 2 }
                                else if (innerBrace > 0) {
                                    if (ic == '{') innerBrace++
                                    else if (ic == '}') innerBrace--
                                    p++
                                } else if (ic == '`') { p++; break }
                                else p++
                            }
                        }
                        c == '/' && p + 1 < n && tpl[p + 1] == '/' -> {
                            p = tpl.indexOf('\n', p + 2).let { if (it < 0) n else it + 1 }
                        }
                        c == '/' && p + 1 < n && tpl[p + 1] == '*' -> {
                            p = tpl.indexOf("*/", p + 2).let { if (it < 0) n else it + 2 }
                        }
                        c == '{' -> { braceDepth++; p++ }
                        c == '}' -> { braceDepth--; if (braceDepth > 0) p++ }
                        else -> p++
                    }
                }
                if (braceDepth == 0 && p < n && tpl[p] == '}') {
                    val exprRaw = tpl.substring(exprStart, p)
                    val compiledExpr = transpileTsToJs(exprRaw, isTsx)
                    sb.append("\${").append(compiledExpr).append('}')
                    k = p + 1
                    continue
                }
            }
            sb.append(ch)
            k++
        }
        return sb.toString()
    }

    private fun isFunctionParamParenOpen(
        tokens: List<Tok>,
        openIdx: Int,
        hasOuterTernary: Boolean,
        prevSig: (Int) -> Int,
        nextSig: (Int) -> Int,
        findMatch: (Int, String, String) -> Int
    ): Boolean {
        val p = prevSig(openIdx)
        if (p >= 0 && tokens[p].kind == TokKind.IDENT && tokens[p].text in setOf("if", "for", "while", "switch", "catch", "with", "case", "return", "throw", "typeof", "void", "delete", "in", "of", "instanceof", "else", "new", "await", "yield")) {
            return false
        }
        val closeIdx = findMatch(openIdx, "(", ")")
        val afterClose = nextSig(closeIdx)
        if (afterClose < 0) return false
        val afterTxt = tokens[afterClose].text
        if (afterTxt == "=>") return true
        if (afterTxt == ":") {
            if (p >= 0 && tokens[p].text == "?") return false
            val pp = if (p >= 0) prevSig(p) else -1
            if (pp >= 0 && tokens[pp].text in setOf(".", "?.")) return false
            val typeEnd = scanReturnTypeEnd(tokens, afterClose, findMatch)
            val afterType = nextSig(typeEnd)
            val afterTypeTxt = if (afterType >= 0) tokens[afterType].text else ""
            if (hasOuterTernary) {
                return afterTypeTxt == "=>" || (afterTypeTxt == "{" && hasPrecedingKeywordOnStmt(tokens, openIdx, setOf("function")))
            }
            return afterTypeTxt in setOf("{", "=>", ";")
        }
        if (afterTxt == "{") {
            if (p >= 0 && tokens[p].kind == TokKind.IDENT) return true
            if (p >= 0 && tokens[p].text in setOf("function", ">", "*")) return true
        }
        if (afterTxt == ";") {
            if (p >= 0 && (tokens[p].text == "function" || tokens[p].text == "constructor" || (p > 0 && tokens[p].kind == TokKind.IDENT))) {
                return hasPrecedingKeywordOnStmt(tokens, openIdx, setOf("function"))
            }
        }
        return false
    }

    private fun findMatchingBraceRev(tokens: List<Tok>, closeIdx: Int, openCh: String, closeCh: String): Int {
        var depth = 0
        var k = closeIdx
        while (k >= 0) {
            if (tokens[k].kind == TokKind.PUNCT) {
                if (tokens[k].text == closeCh) depth++
                else if (tokens[k].text == openCh) {
                    depth--
                    if (depth == 0) return k
                }
            }
            k--
        }
        return 0
    }

    private fun hasPrecedingKeywordOnStmt(tokens: List<Tok>, idx: Int, keywords: Set<String>): Boolean {
        var k = idx - 1
        while (k >= 0 && k > idx - 24) {
            val t = tokens[k]
            if (t.kind == TokKind.PUNCT && t.text in setOf(";", "{", "}", ")", "=")) return false
            if (t.kind == TokKind.IDENT && t.text in keywords) return true
            k--
        }
        return false
    }

    private fun findStatementStart(tokens: List<Tok>, openParenIdx: Int, prevSig: (Int) -> Int): Int {
        var k = prevSig(openParenIdx)
        var start = openParenIdx
        while (k >= 0 && k > openParenIdx - 24) {
            val t = tokens[k]
            if (t.kind == TokKind.PUNCT && t.text in setOf(";", "{", "}")) break
            if (t.kind == TokKind.IDENT && t.text in setOf("export", "default", "async", "function", "public", "private", "protected", "static", "abstract", "override")) {
                start = k
            } else if (t.kind == TokKind.IDENT && start == openParenIdx) {
                start = k
            } else if (t.kind != TokKind.PUNCT || t.text !in setOf("<", ">", ",")) {
                break
            }
            k = prevSig(k)
        }
        return start
    }

    private fun scanAnnotationEnd(tokens: List<Tok>, colonIdx: Int, stopAtNewline: Boolean): Int {
        var k = colonIdx + 1
        var depth = 0
        var angle = 0
        var lastValid = colonIdx
        while (k < tokens.size) {
            val t = tokens[k]
            if (t.kind == TokKind.PUNCT) {
                when (t.text) {
                    "{", "(", "[" -> depth++
                    "}" -> {
                        if (depth == 0) return lastValid
                        depth--
                    }
                    ")", "]" -> {
                        if (depth == 0) return lastValid
                        depth--
                    }
                    "<" -> angle++
                    ">" -> angle = (angle - 1).coerceAtLeast(0)
                    ">>" -> angle = (angle - 2).coerceAtLeast(0)
                    ">>>" -> angle = (angle - 3).coerceAtLeast(0)
                    ",", ";", "=" -> if (depth == 0 && angle == 0) return lastValid
                }
            } else if (stopAtNewline && t.kind == TokKind.WS && t.text.contains('\n') && depth == 0 && angle == 0 && lastValid > colonIdx) {
                val lastTxt = tokens[lastValid].text
                if (lastTxt !in setOf("|", "&", "=>")) {
                    var n = k + 1
                    while (n < tokens.size && tokens[n].kind in setOf(TokKind.WS, TokKind.COMMENT)) n++
                    if (n >= tokens.size || tokens[n].text !in setOf("|", "&", "=>")) {
                        return lastValid
                    }
                }
            }
            if (t.kind != TokKind.WS && t.kind != TokKind.COMMENT) lastValid = k
            k++
        }
        return lastValid
    }

    private fun scanReturnTypeEnd(tokens: List<Tok>, colonIdx: Int, findMatch: (Int, String, String) -> Int): Int {
        var k = colonIdx + 1
        var depth = 0
        var angle = 0
        var pendingTypeArrows = 0
        var lastValid = colonIdx
        while (k < tokens.size) {
            val t = tokens[k]
            if (t.kind == TokKind.PUNCT) {
                when (t.text) {
                    "(" -> {
                        if (depth == 0 && angle == 0) {
                            val closeP = findMatch(k, "(", ")")
                            var nAfter = closeP + 1
                            while (nAfter < tokens.size && tokens[nAfter].kind in setOf(TokKind.WS, TokKind.COMMENT)) nAfter++
                            if (nAfter < tokens.size && tokens[nAfter].text == "=>") {
                                pendingTypeArrows++
                            }
                        }
                        depth++
                    }
                    "[" -> depth++
                    ")", "]" -> {
                        if (depth == 0) return lastValid
                        depth--
                    }
                    "{" -> {
                        if (depth == 0 && angle == 0) {
                            val closeB = findMatch(k, "{", "}")
                            var nAfter = closeB + 1
                            while (nAfter < tokens.size && tokens[nAfter].kind in setOf(TokKind.WS, TokKind.COMMENT)) nAfter++
                            if (nAfter < tokens.size && tokens[nAfter].text in setOf("{", "=>", "|", "&")) {
                                depth++
                            } else {
                                return lastValid
                            }
                        } else {
                            depth++
                        }
                    }
                    "}" -> depth = (depth - 1).coerceAtLeast(0)
                    "<" -> angle++
                    ">" -> angle = (angle - 1).coerceAtLeast(0)
                    ">>" -> angle = (angle - 2).coerceAtLeast(0)
                    ">>>" -> angle = (angle - 3).coerceAtLeast(0)
                    "=>" -> if (depth == 0 && angle == 0) {
                        if (pendingTypeArrows > 0) pendingTypeArrows-- else return lastValid
                    }
                    ";", "," -> if (depth == 0 && angle == 0) return lastValid
                }
            }
            if (t.kind != TokKind.WS && t.kind != TokKind.COMMENT) lastValid = k
            k++
        }
        return lastValid
    }

    private fun scanAsTypeEnd(tokens: List<Tok>, asIdx: Int, findMatch: (Int, String, String) -> Int): Int {
        var k = asIdx + 1
        var depth = 0
        var angle = 0
        var lastValid = asIdx
        while (k < tokens.size) {
            val t = tokens[k]
            if (t.kind == TokKind.PUNCT) {
                when (t.text) {
                    "(", "[", "{" -> depth++
                    ")", "]", "}" -> {
                        if (depth == 0) return lastValid
                        depth--
                    }
                    "<" -> angle++
                    ">" -> angle = (angle - 1).coerceAtLeast(0)
                    ">>" -> angle = (angle - 2).coerceAtLeast(0)
                    ">>>" -> angle = (angle - 3).coerceAtLeast(0)
                    ",", ";", "=", "?", ":", "&&", "||", "??", "===", "!==", "==", "!=", "+", "-", "*", "/", "." -> {
                        if (depth == 0 && angle == 0 && t.text != ".") {
                            return lastValid
                        }
                    }
                }
            } else if (t.kind == TokKind.WS && t.text.contains('\n') && depth == 0 && angle == 0) {
                return lastValid
            }
            if (t.kind != TokKind.WS && t.kind != TokKind.COMMENT) lastValid = k
            k++
        }
        return lastValid
    }

    private fun looksLikeGenericTypeArgs(
        tokens: List<Tok>,
        ltIdx: Int,
        isTsx: Boolean,
        prevSig: (Int) -> Int,
        nextSig: (Int) -> Int,
        findMatch: (Int, String, String) -> Int
    ): Boolean {
        val p = prevSig(ltIdx)
        val isArrowGenericPos = !isTsx && (p < 0 || tokens[p].text in setOf("=", "(", ",", ":", "return", "export", "default", "async", ";", "{", "}"))
        val isNamedGenericPos = p >= 0 && (tokens[p].kind == TokKind.IDENT || tokens[p].text == ")") &&
            (tokens[p].text !in REGEX_PREFIX_KEYWORDS || tokens[p].text in setOf("new", "return", "export", "default", "async"))
        if (!isArrowGenericPos && !isNamedGenericPos) return false

        val endGt = findMatchingAngle(tokens, ltIdx)
        if (endGt <= ltIdx) return false

        for (k in (ltIdx + 1) until endGt) {
            val txt = tokens[k].text
            if (txt in setOf(";", "&&", "||", "==", "===", "!=", "!==", "++", "--", "+=", "-=")) return false
        }

        val afterGt = nextSig(endGt)
        if (afterGt < 0) return false
        val afterTxt = tokens[afterGt].text
        if (isArrowGenericPos && afterTxt == "(") {
            val closeP = findMatch(afterGt, "(", ")")
            val afterP = nextSig(closeP)
            return afterP >= 0 && tokens[afterP].text in setOf(":", "=>")
        }
        return afterTxt in setOf("(", "{", "=>", "extends", "implements", ".")
    }

    private fun findMatchingAngle(tokens: List<Tok>, ltIdx: Int): Int {
        var depth = 0
        var paren = 0
        var k = ltIdx
        val limit = (ltIdx + 80).coerceAtMost(tokens.size)
        while (k < limit) {
            val t = tokens[k]
            if (t.kind == TokKind.PUNCT) {
                when (t.text) {
                    "(", "[", "{" -> paren++
                    ")", "]", "}" -> if (paren == 0) return -1 else paren--
                    "<" -> if (paren == 0) depth++
                    "<<" -> if (paren == 0) return -1
                    ">" -> if (paren == 0) {
                        depth--
                        if (depth == 0) return k
                    }
                    ">>" -> if (paren == 0) {
                        if (depth < 2) return -1
                        depth -= 2
                        if (depth == 0) return k
                    }
                    ">>>" -> if (paren == 0) {
                        if (depth < 3) return -1
                        depth -= 3
                        if (depth == 0) return k
                    }
                    ";" -> return -1
                }
            }
            k++
        }
        return -1
    }

    private fun findParamIdentAfterModifiers(tokens: List<Tok>, modIdx: Int): Int {
        var k = modIdx + 1
        while (k < tokens.size && k < modIdx + 8) {
            val t = tokens[k]
            if (t.kind == TokKind.IDENT && t.text !in setOf("public", "private", "protected", "readonly", "override")) {
                return k
            }
            if (t.kind == TokKind.PUNCT && t.text in setOf(":", ",", ")", "=")) return -1
            k++
        }
        return -1
    }

    private fun findEnclosingCtorBodyOpen(tokens: List<Tok>, paramIdx: Int): Int? {
        var p = paramIdx - 1
        var depth = 1
        while (p >= 0 && depth > 0) {
            if (tokens[p].text == ")") depth++
            else if (tokens[p].text == "(") depth--
            p--
        }
        var kw = p
        while (kw >= 0 && tokens[kw].kind in setOf(TokKind.WS, TokKind.COMMENT)) kw--
        if (kw < 0 || tokens[kw].text != "constructor") return null

        var k = paramIdx
        var pd = 1
        while (k < tokens.size && pd > 0) {
            if (tokens[k].text == "(") pd++
            else if (tokens[k].text == ")") pd--
            k++
        }
        while (k < tokens.size && tokens[k].text != "{") k++
        return if (k < tokens.size) k else null
    }
}
