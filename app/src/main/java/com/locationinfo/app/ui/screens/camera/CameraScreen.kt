package com.locationinfo.app.ui.screens.camera

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.camera.CameraRules
import com.locationinfo.app.core.model.CameraMedia
import com.locationinfo.app.core.model.CameraMediaKind
import com.locationinfo.app.data.AppStore
import com.locationinfo.app.data.CameraLibrary
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.EmptyHint
import com.locationinfo.app.ui.components.FormGroup
import com.locationinfo.app.ui.components.InfoPreference
import com.locationinfo.app.ui.components.LabeledField
import com.locationinfo.app.ui.components.LocalGlassBackdrop
import com.locationinfo.app.ui.components.Metrics
import com.locationinfo.app.ui.components.PreferenceGroup
import com.locationinfo.app.ui.components.PreferenceHint
import com.locationinfo.app.ui.components.ScreenScaffold
import com.locationinfo.app.ui.components.SecondaryButton
import com.locationinfo.app.ui.components.VerticalGap
import com.locationinfo.app.ui.components.rememberMessenger
import com.locationinfo.app.ui.components.topBarScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 虚拟摄像头页。
 *
 * 结构按 `docs/CONTRACTS.md` 的功能页骨架：总开关 → 当前环境 → 素材列表（列表最后一行是导入） → 高级参数 → 脚注。
 *
 * 素材导入是**显式的批量动作**（可以直接落库），编辑名称 / 旋转 / 镜像走三级编辑页（保存才落库）。
 */
@Composable
fun CameraScreen(onBack: () -> Unit) {
  val config by AppStore.config.collectAsState()
  val camera = config.camera
  val media = camera.media
  val current = camera.selected()
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  val messenger = rememberMessenger()
  var editingId by remember { mutableStateOf<String?>(null) }

  // 导入逻辑只有一份：视频 / 图片两个入口只是 MIME 不同
  fun applyImport(uri: android.net.Uri?) {
    if (uri == null) return
    scope.launch {
      when (val result = withContext(Dispatchers.IO) { CameraLibrary.import(context, uri) }) {
        is CameraLibrary.ImportResult.Failed -> messenger.show("导入失败：${result.reason}")
        is CameraLibrary.ImportResult.Ok -> {
          val imported = result.media
          AppStore.update { cfg ->
            cfg.copy(
                camera =
                    cfg.camera.copy(
                        media = cfg.camera.media + imported,
                        mediaId = cfg.camera.mediaId.ifBlank { imported.id },
                    )
            )
          }
          messenger.show("已导入 ${imported.name}")
        }
      }
    }
  }

  val importVideo =
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        applyImport(uri)
      }
  val importImage =
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        applyImport(uri)
      }

  val editing = media.firstOrNull { it.id == editingId }
  // 编辑页是页面内三级页：必须自己拦一层返回，否则系统返回会直接退回地图
  BackHandler(enabled = editing != null) { editingId = null }

  if (editing != null) {
    CameraMediaEditor(
        media = editing,
        onDismiss = { editingId = null },
        onSaved = { updated ->
          AppStore.update { cfg ->
            cfg.copy(
                camera =
                    cfg.camera.copy(
                        media = cfg.camera.media.map { if (it.id == updated.id) updated else it }
                    )
            )
          }
          editingId = null
        },
        onDeleted = {
          scope.launch {
            withContext(Dispatchers.IO) { CameraLibrary.delete(context, editing) }
            AppStore.update { cfg ->
              val rest = cfg.camera.media.filterNot { it.id == editing.id }
              cfg.copy(
                  camera =
                      cfg.camera.copy(
                          media = rest,
                          mediaId =
                              if (cfg.camera.mediaId == editing.id) rest.firstOrNull()?.id ?: ""
                              else cfg.camera.mediaId,
                      )
              )
            }
          }
          editingId = null
        },
    )
    return
  }

  ScreenScaffold(title = "虚拟摄像头", subtitle = "把相机画面替换成你选择的素材", onBack = onBack) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding)
    ) {
      PreferenceGroup("总开关") {
        SwitchPreference(
            title = "启用摄像头模拟",
            startAction = {
              AppIcon(
                  R.drawable.ic_camera,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = camera.enabled,
            onCheckedChange = { checked ->
              AppStore.update { it.copy(camera = it.camera.copy(enabled = checked)) }
            },
        )
        SwitchPreference(
            title = "预览也替换（实验性）",
            startAction = {
              AppIcon(
                  R.drawable.ic_camera,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = camera.previewReplace,
            enabled = camera.enabled,
            onCheckedChange = { checked ->
              AppStore.update { it.copy(camera = it.camera.copy(previewReplace = checked)) }
            },
        )
        SwitchPreference(
            title = "拍照也使用素材画面",
            startAction = {
              AppIcon(
                  R.drawable.ic_check,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            checked = camera.fakePhoto,
            enabled = camera.enabled,
            onCheckedChange = { checked ->
              AppStore.update { it.copy(camera = it.camera.copy(fakePhoto = checked)) }
            },
        )
      }

      VerticalGap()
      PreferenceGroup("当前环境") {
        InfoPreference(
            "生效条件",
            if (camera.enabled) "已开启" else "未开启",
            valueColor =
                if (camera.enabled) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        InfoPreference("当前素材", current?.name ?: "未选择")
        InfoPreference("素材数量", "${media.size} 个")
        InfoPreference(
            "拍照替换",
            if (camera.fakePhoto) "素材画面" else "真实画面",
        )
      }

      VerticalGap()
      PreferenceGroup("素材列表") {
        // 列表为空时也要能导入，所以「导入」行永远在列表最后一行
        if (media.isEmpty()) {
          EmptyHint("还没有素材，点下面「导入视频」或「导入图片」")
        } else {
          media.forEach { item ->
            ArrowPreference(
                title = item.name,
                summary = (if (item.id == camera.mediaId) "当前 · " else "") + item.summary(),
                startAction = {
                  AppIcon(
                      if (item.kind == CameraMediaKind.VIDEO) R.drawable.ic_play
                      else R.drawable.ic_camera,
                      contentDescription = null,
                      tint = MiuixTheme.colorScheme.onBackground,
                  )
                },
                onClick = {
                  AppStore.update { cfg -> cfg.copy(camera = cfg.camera.copy(mediaId = item.id)) }
                },
                endActions = {
                  GlassIconButton(onClick = { editingId = item.id }) {
                    AppIcon(
                        icon = R.drawable.ic_edit,
                        contentDescription = "编辑素材",
                        tint = MiuixTheme.colorScheme.onBackground,
                    )
                  }
                },
            )
          }
        }
        ArrowPreference(
            title = "导入视频",
            startAction = {
              AppIcon(
                  R.drawable.ic_play,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { importVideo.launch(arrayOf("video/*")) },
        )
        ArrowPreference(
            title = "导入图片",
            startAction = {
              AppIcon(
                  R.drawable.ic_add,
                  contentDescription = null,
                  tint = MiuixTheme.colorScheme.onBackground,
              )
            },
            onClick = { importImage.launch(arrayOf("image/*")) },
        )
      }

      PreferenceHint("点素材 = 设为当前素材；行尾按钮进编辑页（改名 / 旋转 / 删除）。改完要重开目标应用的相机才生效。")

      VerticalGap()
      PreferenceHint(
          "已知范围：Camera1 与 Camera2 的取景/预览画面会替换；" +
              "直接读 YUV 帧的应用（部分视频通话、扫码 SDK）目前仍是真实画面；" +
              "录音（麦克风）替换不在本版本内。"
      )
      VerticalGap(24)
    }
  }
}

/** 素材编辑页（三级页）：名称 / 旋转 / 镜像 / 循环，删除在右上角。 */
@Composable
private fun CameraMediaEditor(
    media: CameraMedia,
    onDismiss: () -> Unit,
    onSaved: (CameraMedia) -> Unit,
    onDeleted: () -> Unit,
) {
  var draft by remember(media.id) { mutableStateOf(media) }
  var confirmDelete by remember { mutableStateOf(false) }
  val rotations = remember { listOf(0, 90, 180, 270) }
  val labels = remember { rotations.map { "$it°" } }

  ScreenScaffold(
      title = "编辑素材",
      subtitle = draft.name,
      onBack = onDismiss,
      actions = {
        GlassIconButton(onClick = { confirmDelete = true }) {
          AppIcon(
              icon = R.drawable.ic_delete,
              contentDescription = "删除素材",
              tint = MiuixTheme.colorScheme.error,
          )
        }
      },
  ) { padding ->
    Column(
        modifier =
            Modifier.fillMaxSize()
                .topBarScroll()
                .verticalScroll(rememberScrollState(), overscrollEffect = null)
                .padding(padding)
    ) {
      PreferenceGroup("素材") {
        InfoPreference("类型", draft.kind.label)
        InfoPreference(
            "尺寸",
            if (draft.width > 0) "${draft.width}×${draft.height}" else "未知",
        )
        if (draft.kind == CameraMediaKind.VIDEO) {
          InfoPreference("时长", formatDuration(draft.durationMs))
        }
        InfoPreference("文件大小", formatSize(draft.sizeBytes))
      }

      VerticalGap(8)
      FormGroup {
        LabeledField(
            label = "名称",
            value = draft.name,
            onValueChange = { text -> draft = draft.copy(name = text.take(40)) },
        )
      }

      VerticalGap()
      PreferenceGroup("画面") {
        GlassDropdownPreference(
            backdrop = LocalGlassBackdrop.current,
            title = "旋转",
            items = labels,
            selectedIndex =
                rotations.indexOf(CameraRules.normalizeRotation(draft.rotation)).coerceAtLeast(0),
            onSelectedIndexChange = { index -> draft = draft.copy(rotation = rotations[index]) },
        )
        SwitchPreference(
            title = "水平镜像",
            checked = draft.mirror,
            onCheckedChange = { checked -> draft = draft.copy(mirror = checked) },
        )
        if (draft.kind == CameraMediaKind.VIDEO) {
          SwitchPreference(
              title = "循环播放",
              checked = draft.loop,
              onCheckedChange = { checked -> draft = draft.copy(loop = checked) },
          )
        }
      }

      PreferenceHint("旋转在渲染时应用，不会改动原始文件；镜像用于自拍视角的素材。")

      VerticalGap(8)
      Row(Modifier.fillMaxWidth().padding(horizontal = Metrics.pageMargin)) {
        SecondaryButton(text = "取消", onClick = onDismiss, modifier = Modifier.weight(1f))
        SecondaryButton(
            text = "保存",
            onClick = { onSaved(draft) },
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
      }
      VerticalGap(24)
    }
  }

  if (confirmDelete) {
    ConfirmDialog(
        title = "删除素材",
        summary = "将把「${media.name}」从模块里删除（原文件如果还在系统相册里，不受影响）。",
        onDismiss = { confirmDelete = false },
        onConfirm = {
          confirmDelete = false
          onDeleted()
        },
    )
  }
}

private fun formatDuration(millis: Long): String {
  if (millis <= 0) return "未知"
  val totalSeconds = millis / 1000
  return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
}

private fun formatSize(bytes: Long): String {
  if (bytes <= 0) return "未知"
  val kb = bytes / 1024.0
  return if (kb < 1024) "%.0f KB".format(kb) else "%.1f MB".format(kb / 1024.0)
}
