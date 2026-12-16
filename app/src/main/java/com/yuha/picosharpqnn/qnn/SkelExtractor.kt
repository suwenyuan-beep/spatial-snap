package com.yuha.picosharpqnn.qnn

import android.content.Context
import java.io.File

object SkelExtractor {

    private const val ASSET_ROOT = "qnn_skel"

    fun skelRootDir(context: Context): File =
        File(context.filesDir, ASSET_ROOT)

    fun extractSkel(context: Context, arch: String): String? {
        val ver = arch.lowercase()
        val capVer = ver.replaceFirstChar { it.uppercase() }
        val fileName = "libQnnHtp${capVer}Skel.so"
        val assetFile = "$ASSET_ROOT/$ver/$fileName"
        val outDir = File(skelRootDir(context), ver).apply { mkdirs() }
        val outFile = File(outDir, fileName)

        if (outFile.exists() && outFile.length() > 0L) {
            return outDir.absolutePath
        }

        return try {
            context.assets.open(assetFile).use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            outDir.absolutePath
        } catch (e: Exception) {
            android.util.Log.e("SkelExtractor", "Failed to extract $assetFile", e)
            null
        }
    }
}
