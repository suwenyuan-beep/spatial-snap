package com.yuha.picosharpqnn.platform

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PhotoPickerActivity : FragmentActivity() {

    companion object {
        const val EXTRA_PICK_MODE = "pick_mode"
        const val MODE_PHOTO = "photo"
        const val MODE_DLC_MODELS = "dlc_models"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) {
            finish()
            return@registerForActivityResult
        }
        val app = application as SpatialApplication
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                app.pipeline.importPhotoFromUri(uri)
            }
            if (imported != null) {
                LaunchIntentBus.lastImportedPhoto.value = imported.absolutePath
                Toast.makeText(this@PhotoPickerActivity, "已导入: ${imported.name}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@PhotoPickerActivity, "导入图片失败", Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }

    private val pickDlcFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri == null) {
            finish()
            return@registerForActivityResult
        }
        val app = application as SpatialApplication
        Toast.makeText(this@PhotoPickerActivity, "正在扫描并导入文件夹中的 .dlc 模型...", Toast.LENGTH_SHORT).show()
        scope.launch {
            val (importedCount, totalReady) = withContext(Dispatchers.IO) {
                app.pipeline.importDlcModelsFromTreeUri(treeUri)
            }
            val msg = if (importedCount > 0) {
                if (totalReady >= 5) {
                    "已从文件夹导入 $importedCount 个模型（5/5 已就绪，自动开始首次编译）"
                } else {
                    "已导入 $importedCount 个模型（当前 $totalReady/5，剩余可点一键下载补齐）"
                }
            } else {
                "该文件夹未找到有效 .dlc 模型（需 pe/ie/rest_a/rest_b/rest_c.dlc）"
            }
            app.sceneState.showToast(msg)
            Toast.makeText(this@PhotoPickerActivity, msg, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val mode = intent?.getStringExtra(EXTRA_PICK_MODE) ?: MODE_PHOTO
            if (mode == MODE_DLC_MODELS) {
                runCatching {
                    pickDlcFolderLauncher.launch(null)
                }.onFailure {
                    Toast.makeText(this, "当前系统无可用文件夹选择器", Toast.LENGTH_SHORT).show()
                    finish()
                }
            } else {
                runCatching {
                    pickImageLauncher.launch("image/*")
                }.onFailure {
                    val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "image/*"
                        addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    if (fallback.resolveActivity(packageManager) == null) {
                        Toast.makeText(this, "当前系统无可用图片选择器", Toast.LENGTH_SHORT).show()
                    }
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
