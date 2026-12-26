package com.locationinfo.app.ui.screens.coverage

import com.locationinfo.app.core.model.CellularProfile
import com.locationinfo.app.core.model.WifiProfile

/** Preview text stays behind the owner check; only format/profile data may pass here. */
internal fun coverageWifiPreviewText(profile: WifiProfile, notice: String): String =
    profile.aps.joinToString(
        "\n",
        postfix = "\n\n$notice",
        transform = { ap -> "${ap.ssid.ifBlank { "隐藏热点" }} · ${ap.bssid} · ${ap.frequency} MHz" },
    )

internal fun coverageCellPreviewText(profile: CellularProfile, notice: String): String =
    "${profile.name} · 服务 ${profile.serving.type.label} ${profile.serving.area}/${profile.serving.cellId}，共 ${profile.neighbors.size + 1} 条记录\n\n$notice"

/** Provenance shown with preview only; never stored in the profile itself. */
internal fun coverageHistoryNotice(source: String): String =
    "来源：$source 官方查询；仅用于定位模拟，不表示用户设备已连接该网络。"

/** Creates the preview string only while the request still owns its originating page. */
internal fun coverageDraftText(
    deliver: () -> Boolean,
    notice: String,
    profile: WifiProfile,
): String? =
    if (!deliver()) null
    else coverageWifiPreviewText(profile, notice) + "\n\n${coverageHistoryNotice("WiGLE")}"

internal fun coverageDraftText(
    deliver: () -> Boolean,
    notice: String,
    profile: CellularProfile,
): String? =
    if (!deliver()) null
    else coverageCellPreviewText(profile, notice) + "\n\n${coverageHistoryNotice("OpenCelliD")}"
