package com.pdlayer.tendies.xposed

import android.content.Context
import android.view.ViewGroup
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap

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
                SysUiDepthController.setStatusBarStateController(obj)
                return runCatching {
                    XposedHelpers.getObjectField(obj, "mContext") as? Context
                }.getOrNull() ?: SysUiDepthController.getPanelContext()
            }

            XposedBridge.hookAllConstructors(sbcCls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    SysUiDepthController.setStatusBarStateController(param.thisObject)
                }
            })

            val h1 = XposedBridge.hookAllMethods(sbcCls, "setState", object : XC_MethodHook() {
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
            val h2 = XposedBridge.hookAllMethods(sbcCls, "setDozeAmountInternal", dozeHook)
            val h3 = XposedBridge.hookAllMethods(sbcCls, "setAndReportDozeAmount", dozeHook)
            XposedBridge.log("TendiesXposed: Hooked StatusBarStateControllerImpl (setState=${h1.size} doze=${h2.size + h3.size})")
        }.onFailure {
            XposedBridge.log("TendiesXposed: StatusBarStateControllerImpl hook failed: ${it.message}")
        }

        runCatching {
            val esmCls = XposedHelpers.findClass("com.android.systemui.shade.ShadeExpansionStateManager", cl)
            val listenerCls = XposedHelpers.findClass("com.android.systemui.shade.ShadeExpansionListener", cl)
            val registeredManagers = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))

            fun attachListener(manager: Any) {
                if (!registeredManagers.add(manager)) return
                val proxy = Proxy.newProxyInstance(cl, arrayOf(listenerCls)) { _, method, args ->
                    if (method.name == "onPanelExpansionChanged") {
                        val ev = args?.firstOrNull()
                        if (ev != null) {
                            val fraction = XposedHelpers.getFloatField(ev, "fraction")
                            val expanded = XposedHelpers.getBooleanField(ev, "expanded")
                            val tracking = XposedHelpers.getBooleanField(ev, "tracking")
                            SysUiDepthController.onShadeExpansion(fraction, expanded, tracking)
                        }
                    }
                    null
                }
                XposedHelpers.callMethod(manager, "addExpansionListener", proxy)
                XposedBridge.log("TendiesXposed: Registered ShadeExpansionListener proxy")
            }

            XposedBridge.hookAllConstructors(esmCls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    attachListener(param.thisObject)
                }
            })
            XposedBridge.hookAllMethods(esmCls, "addExpansionListener", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    attachListener(param.thisObject)
                }
            })
            XposedBridge.log("TendiesXposed: Hooked ShadeExpansionStateManager")
        }.onFailure {
            XposedBridge.log("TendiesXposed: ShadeExpansionStateManager hook failed: ${it.message}")
        }
    }
}
