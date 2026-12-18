package io.github.yigui.fulwin.wristlink.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import io.github.yigui.fulwin.digitalkey.BleLinkState
import io.github.yigui.fulwin.digitalkey.KeyBlocker
import io.github.yigui.fulwin.digitalkey.KeySnapshot
import io.github.yigui.fulwin.digitalkey.ProvisioningState
import io.github.yigui.fulwin.wristlink.ProximityRuntimeState
import io.github.yigui.fulwin.wristlink.ProximitySensitivity
import io.github.yigui.fulwin.wristlink.ProximityZone

/**
 * Redesigned circular OLED sheet for Watch BLE Digital Key & Proximity Auto-Control.
 * Focuses on clear status, silent background BLE link, proximity controls, and minimal key management
 * without technical clutter or duplicate vehicle control buttons.
 */
class WatchDigitalKeySheet(context: Context) : BaseSwipeUpDrawer(context, "蓝牙钥匙") {
    var onRequestPermissions: (() -> Unit)? = null
    var onRefreshStatus: (() -> Unit)? = null
    var onConnectBleKey: (() -> Unit)? = null
    var onDisconnect: (() -> Unit)? = null
    var onActivateKey: (() -> Unit)? = null
    var onDeleteLocalKey: (() -> Unit)? = null
    var onToggleDemoSim: ((Boolean) -> Unit)? = null
    var onTogglePassiveMode: ((Boolean) -> Unit)? = null

    // Proximity auto-control callbacks (consolidated into Bluetooth Key settings)
    var onToggleProximityEnabled: ((Boolean) -> Unit)? = null
    var onToggleProximityUnlock: ((Boolean) -> Unit)? = null
    var onToggleProximityLock: ((Boolean) -> Unit)? = null
    var onCycleProximitySensitivity: (() -> Unit)? = null
    var onRequestBackgroundLocation: (() -> Unit)? = null
    var onRequestIgnoreBatteryOptimization: (() -> Unit)? = null

    private val bodyContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
    }

    init {
        contentCol.addView(
            bodyContainer,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
    }

    fun render(snapshot: KeySnapshot, proximity: ProximityRuntimeState, isDemoSession: Boolean) {
        bodyContainer.removeAllViews()
        val gap = WatchTheme.dpInt(context, 9f)
        val pillH = WatchTheme.dpInt(context, 34f)

        val isReady = snapshot.provisioning == ProvisioningState.LOCAL_MATERIAL_READY
        val isAuthenticated = snapshot.link == BleLinkState.AUTHENTICATED
        val isConnecting = snapshot.link in setOf(
            BleLinkState.SCANNING,
            BleLinkState.CONNECTING,
            BleLinkState.DISCOVERING_SERVICES,
            BleLinkState.AWAITING_BOND,
            BleLinkState.AUTHENTICATING,
        )
        val hasPermissions = snapshot.missingPermissions.isEmpty()

        // 1. Hero Status & Connection Card
        val heroAccent = when {
            isAuthenticated -> WatchTheme.SIGNAL_EMERALD
            !hasPermissions || !snapshot.bluetoothEnabled -> WatchTheme.THERMAL_CORAL
            isConnecting -> WatchTheme.ELECTRIC_CYAN
            isReady -> WatchTheme.ELECTRIC_CYAN
            snapshot.provisioning in setOf(ProvisioningState.EXPIRED, ProvisioningState.REVOKED) -> WatchTheme.THERMAL_CORAL
            else -> WatchTheme.AMBER_GOLD
        }

        val heroCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    WatchTheme.withAlpha(heroAccent, 0.16f),
                    WatchTheme.SURFACE_DARK,
                ),
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = WatchTheme.dp(context, 22f)
                setStroke(
                    WatchTheme.dpInt(context, 1.1f).coerceAtLeast(1),
                    WatchTheme.withAlpha(heroAccent, 0.42f),
                )
            }
            val p = WatchTheme.dpInt(context, 12f)
            setPadding(p, WatchTheme.dpInt(context, 12f), p, WatchTheme.dpInt(context, 11f))
        }

        // Status indicator dot + crisp state title
        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val statusDot = View(context).apply {
            background = WatchTheme.circleDrawable(context, heroAccent, 0, 0f)
        }
        val statusTitle = TextView(context).apply {
            text = when {
                isAuthenticated -> "蓝牙钥匙已连接"
                snapshot.link == BleLinkState.AWAITING_BOND -> "请在手表确认配对"
                isConnecting -> "正在静默连接车辆…"
                !hasPermissions -> "需要蓝牙与定位权限"
                !snapshot.bluetoothEnabled -> "请先开启手表蓝牙"
                snapshot.provisioning == ProvisioningState.PROVISIONING -> "正在开通蓝牙钥匙…"
                isReady -> "蓝牙钥匙已就绪"
                snapshot.provisioning == ProvisioningState.EXPIRED -> "蓝牙钥匙已过期"
                snapshot.provisioning == ProvisioningState.REVOKED -> "蓝牙钥匙已撤销"
                else -> "尚未开通蓝牙钥匙"
            }
            textSize = 13.5f
            typeface = WatchTheme.boldTypeface
            setTextColor(WatchTheme.TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(WatchTheme.dpInt(context, 6f), 0, 0, 0)
        }
        statusRow.addView(statusDot, LinearLayout.LayoutParams(WatchTheme.dpInt(context, 8f), WatchTheme.dpInt(context, 8f)))
        statusRow.addView(statusTitle, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        heroCard.addView(statusRow)

        val scanPauseHint = formatScanPauseReason(proximity.scanPauseReason)
        val subtitleText = when {
            isAuthenticated -> "控车优先走蓝牙通道 · 无网络可用"
            isConnecting -> "后台静默扫描与认证中"
            !hasPermissions -> "授权后可在后台自动连接车辆"
            !snapshot.bluetoothEnabled -> "开启蓝牙后自动静默连接车辆"
            snapshot.blocker != KeyBlocker.NONE && snapshot.blockerMessage.isNotBlank() -> snapshot.blockerMessage
            isReady && snapshot.passiveModeEnabled && snapshot.autoConnectPaused ->
                "已手动断开，后台自动连接已暂停"
            isReady && snapshot.passiveModeEnabled && proximity.scanning ->
                "后台扫描中 · 靠近车辆将自动静默连接"
            isReady && snapshot.passiveModeEnabled && scanPauseHint != null ->
                "后台自动连接受限：$scanPauseHint"
            isReady && snapshot.passiveModeEnabled ->
                "靠近车辆将自动静默连接 · 控车蓝牙优先"
            isReady -> "后台自动连接已关闭 · 需手动点击连接"
            snapshot.vehicle?.hasBleConfig == true -> "支持家人授权独立开通，不影响手机原钥匙"
            else -> "登录奇瑞账号并选择支持蓝牙钥匙的车辆"
        }
        heroCard.addView(TextView(context).apply {
            text = subtitleText
            textSize = 10f
            setTextColor(
                if (snapshot.blocker != KeyBlocker.NONE && !isAuthenticated && !isReady) heroAccent else WatchTheme.TEXT_SECONDARY,
            )
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 4f), 0, WatchTheme.dpInt(context, 8f))
        })

        // Single contextual primary action in Hero Card (no duplicate buttons)
        val canConnect = !isDemoSession && isReady && hasPermissions && snapshot.bluetoothEnabled &&
            !snapshot.vehicle?.bleMac.isNullOrBlank()
        when {
            !hasPermissions -> {
                heroCard.addView(
                    HoldActionButton(context, isPill = true).apply {
                        label = "授予蓝牙与定位权限"
                        accentColor = WatchTheme.THERMAL_CORAL
                        isActiveState = true
                        riskLevel = 1
                        onTrigger = { onRequestPermissions?.invoke() }
                    },
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, pillH),
                )
            }
            isReady -> {
                val activeLink = isAuthenticated || isConnecting
                heroCard.addView(
                    HoldActionButton(context, isPill = true).apply {
                        label = when {
                            isAuthenticated -> "断开蓝牙连接"
                            isConnecting -> "取消当前连接"
                            else -> "立即连接车辆"
                        }
                        accentColor = when {
                            isAuthenticated -> WatchTheme.SIGNAL_EMERALD
                            isConnecting -> WatchTheme.AMBER_GOLD
                            else -> WatchTheme.ELECTRIC_CYAN
                        }
                        isActiveState = isAuthenticated
                        isEnabled = activeLink || canConnect
                        riskLevel = 1
                        onTrigger = {
                            if (activeLink) onDisconnect?.invoke() else onConnectBleKey?.invoke()
                        }
                    },
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, pillH),
                )
            }
            snapshot.provisioning in setOf(
                ProvisioningState.UNKNOWN,
                ProvisioningState.MISSING_CONFIG,
                ProvisioningState.AWAITING_INVITATION,
                ProvisioningState.ELIGIBLE,
                ProvisioningState.PROVISIONING,
            ) -> {
                val isProvisioning = snapshot.provisioning == ProvisioningState.PROVISIONING
                heroCard.addView(
                    HoldActionButton(context, isPill = true).apply {
                        label = if (isProvisioning) "正在开通受邀钥匙…" else "开通本表蓝牙钥匙"
                        accentColor = WatchTheme.ELECTRIC_CYAN
                        isActiveState = true
                        isLoading = isProvisioning
                        isEnabled = !isDemoSession && !isProvisioning
                        riskLevel = 1
                        onTrigger = { onActivateKey?.invoke() }
                    },
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, pillH),
                )
            }
        }

        bodyContainer.addView(
            heroCard,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = gap
            },
        )

        val smallPillH = WatchTheme.dpInt(context, 32f)
        val innerGap = WatchTheme.dpInt(context, 6f)

        // 2. Independent Background Auto-Connect Card
        val showPassiveCard = !isDemoSession && isReady
        if (showPassiveCard) {
            val passiveOn = snapshot.passiveModeEnabled
            val passivePaused = passiveOn && snapshot.autoConnectPaused
            val passiveRestricted = passiveOn && !passivePaused && !isAuthenticated &&
                (!hasPermissions || !snapshot.bluetoothEnabled || scanPauseHint != null)

            val passiveCard = cardContainer()
            val passiveHeaderRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            passiveHeaderRow.addView(sectionHeader("后台自动连接"))
            val passiveBadgeText = when {
                !passiveOn -> "已关闭"
                passivePaused -> "已暂停"
                isAuthenticated -> "已连接"
                proximity.scanning -> "扫描中"
                passiveRestricted -> "待就绪"
                else -> "已开启"
            }
            val passiveBadgeColor = when {
                !passiveOn -> WatchTheme.TEXT_SECONDARY
                passivePaused || passiveRestricted -> WatchTheme.AMBER_GOLD
                isAuthenticated || proximity.scanning -> WatchTheme.SIGNAL_EMERALD
                else -> WatchTheme.ELECTRIC_CYAN
            }
            passiveHeaderRow.addView(
                statusChip(passiveBadgeText, passiveBadgeColor),
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = WatchTheme.dpInt(context, 6f)
                },
            )
            passiveCard.addView(passiveHeaderRow)

            val passiveSubLine = when {
                !passiveOn -> "关闭后靠近车辆不会自动建连，需手动点击连接"
                passivePaused -> "手动断开后已暂停自动重连，可恢复或直接关闭"
                isAuthenticated -> "已静默建连 · 离开断开后将自动恢复扫描"
                !proximity.lastError.isNullOrBlank() -> proximity.lastError
                scanPauseHint != null -> scanPauseHint
                proximity.scanning -> "后台扫描中 · 靠近车辆自动认证，不主动控车"
                else -> "靠近车辆自动静默连接，不主动解锁或上锁"
            }
            passiveCard.addView(TextView(context).apply {
                text = passiveSubLine
                textSize = 9.5f
                setTextColor(
                    if (passivePaused || passiveRestricted || (!isAuthenticated && !proximity.lastError.isNullOrBlank())) {
                        WatchTheme.AMBER_GOLD
                    } else {
                        WatchTheme.TEXT_SECONDARY
                    },
                )
                gravity = Gravity.CENTER
                setPadding(0, WatchTheme.dpInt(context, 3f), 0, WatchTheme.dpInt(context, 7f))
            })

            val showPassiveRetention = passiveOn && (!proximity.backgroundLocationGranted || !proximity.ignoringBatteryOptimizations)
            if (passivePaused) {
                val pausedRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                pausedRow.addView(
                    HoldActionButton(context, isPill = true).apply {
                        label = "恢复连接"
                        accentColor = WatchTheme.AMBER_GOLD
                        isActiveState = true
                        riskLevel = 1
                        onTrigger = { onTogglePassiveMode?.invoke(true) }
                    },
                    LinearLayout.LayoutParams(0, smallPillH, 1f).apply { marginEnd = WatchTheme.dpInt(context, 5f) },
                )
                pausedRow.addView(
                    HoldActionButton(context, isPill = true).apply {
                        label = "直接关闭"
                        accentColor = WatchTheme.TEXT_SECONDARY
                        riskLevel = 1
                        onTrigger = { onTogglePassiveMode?.invoke(false) }
                    },
                    LinearLayout.LayoutParams(0, smallPillH, 1f),
                )
                passiveCard.addView(
                    pausedRow,
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                        if (showPassiveRetention || passiveOn) bottomMargin = innerGap
                    },
                )
            } else {
                passiveCard.addView(
                    HoldActionButton(context, isPill = true).apply {
                        label = if (passiveOn) "后台自动连接 · 开" else "后台自动连接 · 关"
                        accentColor = if (passiveOn) WatchTheme.SIGNAL_EMERALD else WatchTheme.ELECTRIC_CYAN
                        isActiveState = passiveOn
                        riskLevel = 1
                        onTrigger = { onTogglePassiveMode?.invoke(!passiveOn) }
                    },
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH).apply {
                        if (showPassiveRetention || passiveOn) bottomMargin = innerGap
                    },
                )
            }

            if (passiveOn) {
                if (!proximity.backgroundLocationGranted) {
                    passiveCard.addView(
                        HoldActionButton(context, isPill = true).apply {
                            label = "授予后台位置（熄屏必需）"
                            accentColor = WatchTheme.THERMAL_CORAL
                            riskLevel = 1
                            onTrigger = { onRequestBackgroundLocation?.invoke() }
                        },
                        LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH).apply {
                            bottomMargin = if (!proximity.ignoringBatteryOptimizations) innerGap else 0
                        },
                    )
                }
                if (!proximity.ignoringBatteryOptimizations) {
                    passiveCard.addView(
                        HoldActionButton(context, isPill = true).apply {
                            label = "允许后台常驻（忽略电池优化）"
                            accentColor = WatchTheme.AMBER_GOLD
                            riskLevel = 1
                            onTrigger = { onRequestIgnoreBatteryOptimization?.invoke() }
                        },
                        LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH),
                    )
                }
                if (hasPermissions && proximity.backgroundLocationGranted && proximity.ignoringBatteryOptimizations) {
                    passiveCard.addView(TextView(context).apply {
                        text = "熄屏后台扫描权限已就绪"
                        textSize = 9.5f
                        setTextColor(WatchTheme.SIGNAL_EMERALD)
                        gravity = Gravity.CENTER
                        setPadding(0, WatchTheme.dpInt(context, 2f), 0, 0)
                    })
                }
            }

            bodyContainer.addView(
                passiveCard,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = gap
                },
            )
        }

        // 3. Consolidated Proximity Auto-Control Card
        val proxSettings = proximity.settings
        val proxCard = cardContainer()
        val proxHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        proxHeaderRow.addView(sectionHeader("接近自动控车"))
        val proxBadgeText = when {
            proximity.running && proximity.zone == ProximityZone.NEAR -> "已靠近"
            proximity.running -> "运行中"
            proxSettings.enabled -> "待就绪"
            else -> "已关闭"
        }
        val proxBadgeColor = when {
            proximity.running -> WatchTheme.SIGNAL_EMERALD
            proxSettings.enabled -> WatchTheme.AMBER_GOLD
            else -> WatchTheme.TEXT_SECONDARY
        }
        proxHeaderRow.addView(
            statusChip(proxBadgeText, proxBadgeColor),
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = WatchTheme.dpInt(context, 6f)
            },
        )
        proxCard.addView(proxHeaderRow)

        val proxSubLine = when {
            !proximity.lastError.isNullOrBlank() -> proximity.lastError
            proximity.lastTriggerText.isNotBlank() -> proximity.lastTriggerText
            proxSettings.enabled -> "靠近自动解锁，远离自动上锁（优先蓝牙通道）"
            else -> "开启后靠近车辆自动感应控车"
        }
        proxCard.addView(TextView(context).apply {
            text = proxSubLine
            textSize = 9.5f
            setTextColor(
                if (!proximity.lastError.isNullOrBlank()) WatchTheme.THERMAL_CORAL else WatchTheme.TEXT_SECONDARY,
            )
            gravity = Gravity.CENTER
            setPadding(0, WatchTheme.dpInt(context, 3f), 0, WatchTheme.dpInt(context, 7f))
        })

        proxCard.addView(
            HoldActionButton(context, isPill = true).apply {
                label = if (proxSettings.enabled) "接近自动控车 · 开" else "接近自动控车 · 关"
                accentColor = if (proxSettings.enabled) WatchTheme.SIGNAL_EMERALD else WatchTheme.ELECTRIC_CYAN
                isActiveState = proxSettings.enabled
                riskLevel = 1
                onTrigger = { onToggleProximityEnabled?.invoke(!proxSettings.enabled) }
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH).apply {
                if (proxSettings.enabled) bottomMargin = innerGap
            },
        )

        if (proxSettings.enabled) {
            val toggleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            toggleRow.addView(
                HoldActionButton(context, isPill = true).apply {
                    label = if (proxSettings.autoUnlockOnApproach) "靠近解锁 · 开" else "靠近解锁 · 关"
                    accentColor = if (proxSettings.autoUnlockOnApproach) WatchTheme.SIGNAL_EMERALD else WatchTheme.TEXT_SECONDARY
                    isActiveState = proxSettings.autoUnlockOnApproach
                    riskLevel = 1
                    onTrigger = { onToggleProximityUnlock?.invoke(!proxSettings.autoUnlockOnApproach) }
                },
                LinearLayout.LayoutParams(0, smallPillH, 1f).apply { marginEnd = WatchTheme.dpInt(context, 5f) },
            )
            toggleRow.addView(
                HoldActionButton(context, isPill = true).apply {
                    label = if (proxSettings.autoLockOnLeave) "远离上锁 · 开" else "远离上锁 · 关"
                    accentColor = if (proxSettings.autoLockOnLeave) WatchTheme.ELECTRIC_CYAN else WatchTheme.TEXT_SECONDARY
                    isActiveState = proxSettings.autoLockOnLeave
                    riskLevel = 1
                    onTrigger = { onToggleProximityLock?.invoke(!proxSettings.autoLockOnLeave) }
                },
                LinearLayout.LayoutParams(0, smallPillH, 1f),
            )
            proxCard.addView(toggleRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = innerGap
            })

            val sensLabel = when (proxSettings.sensitivity) {
                ProximitySensitivity.CLOSE -> "感应距离：近距"
                ProximitySensitivity.STANDARD -> "感应距离：标准"
                ProximitySensitivity.FAR -> "感应距离：远距"
            }
            proxCard.addView(
                HoldActionButton(context, isPill = true).apply {
                    label = sensLabel
                    accentColor = WatchTheme.AMBER_GOLD
                    riskLevel = 1
                    onTrigger = { onCycleProximitySensitivity?.invoke() }
                },
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH).apply {
                    bottomMargin = innerGap
                },
            )

            val showProxRetention = !(showPassiveCard && snapshot.passiveModeEnabled)
            if (showProxRetention) {
                if (!proximity.backgroundLocationGranted) {
                    proxCard.addView(
                        HoldActionButton(context, isPill = true).apply {
                            label = "授予后台位置（熄屏必需）"
                            accentColor = WatchTheme.THERMAL_CORAL
                            riskLevel = 1
                            onTrigger = { onRequestBackgroundLocation?.invoke() }
                        },
                        LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH).apply {
                            bottomMargin = if (!proximity.ignoringBatteryOptimizations) innerGap else 0
                        },
                    )
                }
                if (!proximity.ignoringBatteryOptimizations) {
                    proxCard.addView(
                        HoldActionButton(context, isPill = true).apply {
                            label = "允许后台常驻（忽略电池优化）"
                            accentColor = WatchTheme.AMBER_GOLD
                            riskLevel = 1
                            onTrigger = { onRequestIgnoreBatteryOptimization?.invoke() }
                        },
                        LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH),
                    )
                }
                if (proximity.backgroundLocationGranted && proximity.ignoringBatteryOptimizations) {
                    proxCard.addView(TextView(context).apply {
                        text = "熄屏后台感知已就绪"
                        textSize = 9.5f
                        setTextColor(WatchTheme.SIGNAL_EMERALD)
                        gravity = Gravity.CENTER
                        setPadding(0, WatchTheme.dpInt(context, 2f), 0, 0)
                    })
                }
            }
        }

        bodyContainer.addView(
            proxCard,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = gap
            },
        )

        // 3. Minimal Key Management Card
        val manageCard = cardContainer()
        manageCard.addView(sectionHeader("钥匙管理"))

        val local = snapshot.localKey
        if (local != null) {
            val validText = formatValidity(local.validFromMs, local.expiresMs)
            manageCard.addView(TextView(context).apply {
                text = "有效期：$validText"
                textSize = 10f
                setTextColor(WatchTheme.TEXT_SECONDARY)
                gravity = Gravity.CENTER
                setPadding(0, WatchTheme.dpInt(context, 3f), 0, WatchTheme.dpInt(context, 6f))
            })
        } else {
            manageCard.addView(TextView(context).apply {
                text = if (isDemoSession) "演示模式未绑定真实钥匙" else "本表尚未保存蓝牙钥匙"
                textSize = 10f
                setTextColor(WatchTheme.TEXT_SECONDARY)
                gravity = Gravity.CENTER
                setPadding(0, WatchTheme.dpInt(context, 3f), 0, WatchTheme.dpInt(context, 6f))
            })
        }

        manageCard.addView(
            HoldActionButton(context, isPill = true).apply {
                icon = WatchIcon.REFRESH
                label = "刷新钥匙状态"
                accentColor = WatchTheme.TEXT_PRIMARY
                riskLevel = 1
                onTrigger = { onRefreshStatus?.invoke() }
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH),
        )

        if (isDemoSession) {
            manageCard.addView(
                HoldActionButton(context, isPill = true).apply {
                    label = if (snapshot.demoSimulation) "模拟蓝牙连接：开" else "模拟蓝牙连接：关"
                    accentColor = if (snapshot.demoSimulation) WatchTheme.ELECTRIC_CYAN else WatchTheme.TEXT_SECONDARY
                    isActiveState = snapshot.demoSimulation
                    riskLevel = 1
                    onTrigger = { onToggleDemoSim?.invoke(!snapshot.demoSimulation) }
                },
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, smallPillH).apply {
                    topMargin = innerGap
                },
            )
        } else if (snapshot.provisioning != ProvisioningState.OUTCOME_UNKNOWN &&
            (local != null || snapshot.provisioning in setOf(
                ProvisioningState.LOCAL_MATERIAL_READY,
                ProvisioningState.EXPIRED,
                ProvisioningState.REVOKED,
            ))
        ) {
            manageCard.addView(
                HoldActionButton(context, isPill = true).apply {
                    label = "删除本表钥匙"
                    subLabel = "不影响手机原钥匙"
                    accentColor = WatchTheme.THERMAL_CORAL
                    riskLevel = 1
                    onTrigger = { onDeleteLocalKey?.invoke() }
                },
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, WatchTheme.dpInt(context, 38f)).apply {
                    topMargin = innerGap
                },
            )
        }

        bodyContainer.addView(
            manageCard,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
    }

    private fun cardContainer(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = WatchTheme.pillDrawable(context, WatchTheme.SURFACE_DARK, WatchTheme.BORDER_SUBTLE, 1f, 20f)
        val p = WatchTheme.dpInt(context, 11f)
        setPadding(p, WatchTheme.dpInt(context, 9f), p, WatchTheme.dpInt(context, 10f))
    }

    private fun sectionHeader(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 11.5f
        typeface = WatchTheme.boldTypeface
        setTextColor(WatchTheme.TEXT_PRIMARY)
        gravity = Gravity.CENTER
    }

    private fun statusChip(text: String, accent: Int): TextView = TextView(context).apply {
        this.text = text
        textSize = 9f
        typeface = WatchTheme.mediumTypeface
        setTextColor(accent)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        background = WatchTheme.pillDrawable(
            context,
            fillColor = WatchTheme.withAlpha(accent, 0.14f),
            strokeColor = WatchTheme.withAlpha(accent, 0.45f),
            strokeDp = 0.8f,
            radiusDp = 10f,
        )
        val h = WatchTheme.dpInt(context, 6f)
        val v = WatchTheme.dpInt(context, 2f)
        setPadding(h, v, h, v)
    }

    companion object {
        fun badgeSummary(snapshot: KeySnapshot): String = when {
            snapshot.link == BleLinkState.AUTHENTICATED -> "已连接"
            snapshot.link == BleLinkState.AUTHENTICATING -> "认证中"
            snapshot.link == BleLinkState.SCANNING -> "静默扫描中"
            snapshot.link == BleLinkState.CONNECTING || snapshot.link == BleLinkState.DISCOVERING_SERVICES -> "连接中"
            snapshot.provisioning == ProvisioningState.PROVISIONING -> "开通中"
            snapshot.provisioning == ProvisioningState.LOCAL_MATERIAL_READY -> "已就绪"
            snapshot.missingPermissions.isNotEmpty() -> "待授权"
            snapshot.vehicle?.hasBleConfig == true -> "待开通"
            else -> "未开通"
        }

        private fun formatScanPauseReason(code: String?): String? = when (code?.trim()) {
            null, "", "authenticated", "starting" -> null
            "missing_permission" -> "缺少蓝牙/定位权限"
            "background_location" -> "熄屏后台扫描需要后台定位权限"
            "bluetooth_off" -> "请先开启手表蓝牙"
            "scanner_unavailable" -> "蓝牙扫描器暂不可用"
            "scan_failed" -> "蓝牙扫描异常，稍后自动重试"
            "service_failed" -> "前台保活服务启动失败"
            "auto_connect_paused" -> "手动断开后已暂停自动重连"
            "passive_disabled" -> "后台自动连接已关闭"
            "no_local_key", "no_vehicle", "vehicle_mismatch" -> "当前车辆蓝牙钥匙未就绪"
            else -> code
        }

        private fun formatValidity(validFromMs: Long?, expiresMs: Long?): String {
            if (validFromMs == null && expiresMs == null) return "长期有效"
            val fmt = java.text.SimpleDateFormat("yyyy/MM/dd", java.util.Locale.CHINA)
            val from = validFromMs?.takeIf { it > 0 }?.let { fmt.format(java.util.Date(it)) } ?: "—"
            val to = when {
                expiresMs == null || expiresMs <= 0 -> "长期"
                expiresMs >= 4102444800_000L -> "长期"
                else -> fmt.format(java.util.Date(expiresMs))
            }
            return "$from ~ $to"
        }
    }
}
