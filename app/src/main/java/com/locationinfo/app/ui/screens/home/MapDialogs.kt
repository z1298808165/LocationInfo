package com.locationinfo.app.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.locationinfo.app.R
import com.locationinfo.app.core.geo.GeoPoint
import com.locationinfo.app.core.geo.format
import com.locationinfo.app.data.PlaceResult
import com.locationinfo.app.ui.components.AppDialog
import com.locationinfo.app.ui.components.AppIcon
import com.locationinfo.app.ui.components.ConfirmDialog
import com.locationinfo.app.ui.components.DividerRow
import com.locationinfo.app.ui.components.InlineTextField
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun QuickAction(
    icon: Int,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
  Column(
      modifier =
          modifier
              .clip(RoundedCornerShape(14.dp))
              .background(MiuixTheme.colorScheme.secondaryContainerVariant)
              .clickable { onClick() }
              .padding(vertical = 11.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
  ) {
    AppIcon(icon, label)
    Spacer(Modifier.height(3.dp))
    Text(
        text = label,
        fontSize = MiuixTheme.textStyles.footnote2.fontSize,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
  }
}

/** 常用的几个地标：点一下直接搜，省得每次都调键盘。 */
private val quickPlaces = listOf("天安门", "外滩", "西湖")

@Composable
internal fun SearchDialog(
    query: String,
    onQueryChange: (String) -> Unit,
    results: List<PlaceResult>,
    searching: Boolean,
    hint: String,
    onSearch: () -> Unit,
    onQuickSearch: (String) -> Unit,
    onPick: (PlaceResult) -> Unit,
    onDismiss: () -> Unit,
) {
  AppDialog(title = "搜索地点", onDismiss = onDismiss) {
    Column(Modifier.fillMaxWidth()) {
      // 官方 state 版 TextField 自己持有光标，不需要再手动拼 TextFieldValue
      InlineTextField(
          value = query,
          onValueChange = onQueryChange,
          modifier = Modifier.fillMaxWidth(),
          label = "名称 / 地址",
      )
      Spacer(Modifier.height(10.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        quickPlaces.forEach { place -> QuickChip(text = place, onClick = { onQuickSearch(place) }) }
      }
      Spacer(Modifier.height(12.dp))

      when {
        searching ->
            Text(
                text = "正在搜索…",
                fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(vertical = 6.dp),
            )
        results.isEmpty() ->
            Text(
                text = hint,
                fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(vertical = 6.dp),
            )
        else ->
            Column(
                Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState())
            ) {
              results.forEachIndexed { index, place ->
                SearchResultRow(place = place, onClick = { onPick(place) })
                if (index != results.lastIndex) DividerRow()
              }
            }
      }

      Spacer(Modifier.height(16.dp))
      // 官方 GlassDialogButton：与弹窗同一块玻璃上，不做二次模糊
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassDialogButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
          Text("取消", style = MiuixTheme.textStyles.button)
        }
        GlassDialogButton(
            onClick = onSearch,
            modifier = Modifier.weight(1f),
            enabled = !searching && query.isNotBlank(),
            role = GlassDialogButtonRole.Primary,
        ) {
          Text(if (searching) "搜索中…" else "搜索", style = MiuixTheme.textStyles.button)
        }
      }
    }
  }
}

@Composable
internal fun QuickChip(text: String, onClick: () -> Unit) {
  Box(
      modifier =
          Modifier.clip(RoundedCornerShape(50))
              .background(MiuixTheme.colorScheme.secondaryContainerVariant)
              .clickable { onClick() }
              .padding(horizontal = 14.dp, vertical = 7.dp)
  ) {
    Text(
        text = text,
        fontSize = MiuixTheme.textStyles.footnote1.fontSize,
        color = MiuixTheme.colorScheme.onSecondaryContainerVariant,
    )
  }
}

@Composable
internal fun SearchResultRow(place: PlaceResult, onClick: () -> Unit) {
  Row(
      modifier = Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f)) {
      Text(
          text = place.name.ifBlank { "未命名地点" },
          fontSize = MiuixTheme.textStyles.body2.fontSize,
          maxLines = 1,
      )
      if (place.address.isNotBlank()) {
        Text(
            text = place.address,
            fontSize = MiuixTheme.textStyles.footnote2.fontSize,
            maxLines = 2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
      }
    }
    AppIcon(
        icon = R.drawable.ic_chevron_right,
        contentDescription = null,
        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.size(18.dp),
    )
  }
}

/** Small indirection so the screen can be previewed without the network helper. */
private object OsmGeocoderProxy {
  suspend fun search(query: String): List<PlaceResult> =
      com.locationinfo.app.data.OsmGeocoder.search(query)

  suspend fun reverse(point: GeoPoint): String? =
      com.locationinfo.app.data.OsmGeocoder.reverse(point)
}

@Composable
internal fun FavoritesDialog(
    favorites: List<com.locationinfo.app.core.model.FavoriteLocation>,
    current: GeoPoint,
    onAddCurrent: () -> Unit,
    onJump: (com.locationinfo.app.core.model.FavoriteLocation) -> Unit,
    onRename: (com.locationinfo.app.core.model.FavoriteLocation, String) -> Unit,
    onDelete: (com.locationinfo.app.core.model.FavoriteLocation) -> Unit,
    onDismiss: () -> Unit,
) {
  var editingId by remember { mutableStateOf<String?>(null) }
  var editingText by remember { mutableStateOf("") }
  // 删除收藏前先确认（破坏性操作）
  var pendingDelete by remember {
    mutableStateOf<com.locationinfo.app.core.model.FavoriteLocation?>(null)
  }
  val shown = favorites.take(30)

  AppDialog(
      title = "收藏夹",
      summary = "共 ${favorites.size} 个 · 当前 ${current.format()}",
      onDismiss = onDismiss,
  ) {
    if (shown.isEmpty()) {
      Text(
          text = "还没有收藏地点：在地图上选点后点「收藏当前点」。",
          fontSize = MiuixTheme.textStyles.footnote1.fontSize,
          color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
          modifier = Modifier.padding(vertical = 8.dp),
      )
    } else {
      Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
        shown.forEachIndexed { index, favorite ->
          if (editingId == favorite.id) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
              InlineTextField(
                  value = editingText,
                  onValueChange = { editingText = it },
                  modifier = Modifier.fillMaxWidth(),
                  label = "名称",
              )
              Spacer(Modifier.height(8.dp))
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassDialogButton(
                    onClick = {
                      onRename(favorite, editingText.ifBlank { favorite.name })
                      editingId = null
                    },
                    modifier = Modifier.weight(1f),
                    role = GlassDialogButtonRole.Primary,
                ) {
                  Text("保存", style = MiuixTheme.textStyles.button)
                }
                GlassDialogButton(
                    onClick = { editingId = null },
                    modifier = Modifier.weight(1f),
                ) {
                  Text("取消", style = MiuixTheme.textStyles.button)
                }
              }
            }
          } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(Modifier.weight(1f).clickable { onJump(favorite) }) {
                Text(favorite.name, fontSize = MiuixTheme.textStyles.body2.fontSize, maxLines = 1)
                Text(
                    text = GeoPoint(favorite.latitude, favorite.longitude).format(),
                    fontSize = MiuixTheme.textStyles.footnote2.fontSize,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
              }
              Text(
                  text = "重命名",
                  fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                  color = MiuixTheme.colorScheme.primary,
                  modifier =
                      Modifier.clickable {
                            editingId = favorite.id
                            editingText = favorite.name
                          }
                          .padding(horizontal = 8.dp, vertical = 4.dp),
              )
              Text(
                  text = "删除",
                  fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                  color = MiuixTheme.colorScheme.error,
                  modifier =
                      Modifier.clickable { pendingDelete = favorite }
                          .padding(horizontal = 8.dp, vertical = 4.dp),
              )
            }
          }
          if (index != shown.lastIndex) DividerRow()
        }
      }
    }

    Spacer(Modifier.height(16.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      GlassDialogButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
        Text("关闭", style = MiuixTheme.textStyles.button)
      }
      GlassDialogButton(
          onClick = onAddCurrent,
          modifier = Modifier.weight(1f),
          role = GlassDialogButtonRole.Primary,
      ) {
        Text("收藏当前点", style = MiuixTheme.textStyles.button)
      }
    }
  }
  pendingDelete?.let { favorite ->
    ConfirmDialog(
        title = "删除收藏",
        summary = "将删除「${favorite.name}」，不可撤销。",
        onDismiss = { pendingDelete = null },
        onConfirm = {
          onDelete(favorite)
          pendingDelete = null
        },
    )
  }
}

/** 取「我当前位置」：先试各 provider 的 lastKnown（最快、离线可用），都没有时请求一次实时定位。 */
internal fun queryRealLocation(
    context: android.content.Context,
    onResult: (GeoPoint, String) -> Unit,
    onFail: () -> Unit,
) {
  val manager =
      context.getSystemService(android.content.Context.LOCATION_SERVICE)
          as? android.location.LocationManager
  if (manager == null) {
    onFail()
    return
  }
  val providers =
      listOf(
          android.location.LocationManager.GPS_PROVIDER,
          android.location.LocationManager.NETWORK_PROVIDER,
          android.location.LocationManager.PASSIVE_PROVIDER,
      )
  for (provider in providers) {
    val location = runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
    if (location != null) {
      onResult(GeoPoint(location.latitude, location.longitude), provider)
      return
    }
  }
  // 没有历史定位：请求一次实时定位（网络优先，室内 GPS 可能一直不返回）
  val requested =
      runCatching {
            manager.getCurrentLocation(
                android.location.LocationManager.NETWORK_PROVIDER,
                null,
                context.mainExecutor,
            ) { location ->
              if (location != null) {
                onResult(GeoPoint(location.latitude, location.longitude), "network")
              } else {
                onFail()
              }
            }
            true
          }
          .getOrDefault(false)
  if (!requested) onFail()
}
