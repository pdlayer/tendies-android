package com.pdlayer.tendies.xposed

import android.content.Context
import android.view.ViewGroup
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class TendiesXposedEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when (lpparam.packageName) {
            "com.pdlayer.tendies" -> hookSelf(lpparam.classLoader)
            "com.android.systemui" -> {
                if (lpparam.processName == "com.android.systemui") {
                    hookSystemUi(lpparam.classLoader)
                }
            }
        }
    }

    private fun hookSelf(cl: ClassLoader) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                "com.pdlayer.tendies.xposed.XposedStatus",
                cl,
                "isModuleActive",
                XC_MethodReplacement.returnConstant(true)
            )
        }
    }

    private fun hookSystemUi(cl: ClassLoader) {
        runCatching {
            val panelCls = XposedHelpers.findClass("com.android.systemui.shade.NotificationPanelView", cl)
            val attachHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? ViewGroup ?: return
                    view.post { SysUiDepthController.attachToPanel(view) }
                }
            }
            XposedBridge.hookAllConstructors(panelCls, attachHook)
            XposedBridge.hookAllMethods(panelCls, "onFinishInflate", attachHook)
            XposedBridge.hookAllMethods(panelCls, "onLayout", attachHook)
            XposedBridge.log("TendiesXposed: Hooked NotificationPanelView")
        }.onFailure {
            XposedBridge.log("TendiesXposed: NotificationPanelView hook failed: ${it.message}")
        }

        runCatching {
            val sbcCls = XposedHelpers.findClass("com.android.systemui.statusbar.StatusBarStateControllerImpl", cl)
            fun extractCtx(obj: Any): Context? {
                return runCatching {
                    XposedHelpers.getObjectField(obj, "mContext") as? Context
                }.getOrNull() ?: SysUiDepthController.getPanelContext()
            }

            XposedBridge.hookAllMethods(sbcCls, "setState", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val state = param.args.firstOrNull() as? Int ?: return
                    SysUiDepthController.onStatusBarState(extractCtx(param.thisObject), state)
                }
            })

            XposedBridge.hookAllMethods(sbcCls, "setIsDozing", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val dozing = param.args.firstOrNull() as? Boolean ?: return
                    SysUiDepthController.onDozingChanged(extractCtx(param.thisObject), dozing)
                }
            })

            val dozeHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val amount = param.args.firstOrNull() as? Float ?: return
                    SysUiDepthController.onDozeAmount(extractCtx(param.thisObject), amount)
                }
            }
            XposedBridge.hookAllMethods(sbcCls, "setDozeAmountInternal", dozeHook)
            XposedBridge.hookAllMethods(sbcCls, "setAndReportDozeAmount", dozeHook)
            XposedBridge.log("TendiesXposed: Hooked StatusBarStateControllerImpl")
        }.onFailure {
            XposedBridge.log("TendiesXposed: StatusBarStateControllerImpl hook failed: ${it.message}")
        }

        runCatching {
            val esmCls = XposedHelpers.findClass("com.android.systemui.shade.ShadeExpansionStateManager", cl)
            XposedBridge.hookAllMethods(esmCls, "onPanelExpansionChanged", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val fraction = param.args.getOrNull(0) as? Float ?: return
                    val expanded = param.args.getOrNull(1) as? Boolean ?: (fraction > 0.5f)
                    val tracking = param.args.getOrNull(2) as? Boolean ?: false
                    SysUiDepthController.onShadeExpansion(fraction, expanded, tracking)
                }
            })
            XposedBridge.log("TendiesXposed: Hooked ShadeExpansionStateManager")
        }.onFailure {
            XposedBridge.log("TendiesXposed: ShadeExpansionStateManager hook failed: ${it.message}")
        }
    }
}
