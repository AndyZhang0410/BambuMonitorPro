package com.daxiaamu.bambumonitor

import android.Manifest
import android.app.NotificationManager
import androidx.core.app.NotificationManagerCompat
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

// Only restore the paired printer. Camera access starts in the visible activity.
class MonitorRestoreReceiver:BroadcastReceiver(){
    override fun onReceive(context:Context,intent:Intent){
        if(intent.action!=Intent.ACTION_BOOT_COMPLETED && intent.action!=Intent.ACTION_MY_PACKAGE_REPLACED)return
        val app=context.applicationContext as PanelApp
        if(app.config.value.printer.ready)app.syncPrinterService(fromSystem=true)
    }
}

private fun Context.ownsHome():Boolean {
    if(Build.VERSION.SDK_INT>=29){
        val roles=getSystemService(RoleManager::class.java)
        if(roles?.isRoleAvailable(RoleManager.ROLE_HOME)==true)return roles.isRoleHeld(RoleManager.ROLE_HOME)
    }
    val home=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    return packageManager.resolveActivity(home,PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName==packageName
}

@Composable internal fun DesktopPanel(activity:MainActivity){
    val cfg by activity.app.config.collectAsState()
    var showAlertHelp by remember{mutableStateOf(false)}
    var revision by remember{mutableIntStateOf(0)}
    DisposableEffect(activity){
        val listener=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_RESUME)revision++}
        activity.lifecycle.addObserver(listener)
        onDispose{activity.lifecycle.removeObserver(listener)}
    }
    val pkg=activity.packageName
    val home=remember(revision){runCatching{activity.ownsHome()}.getOrDefault(false)}
    val allowed=remember(revision){activity.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(pkg)}
    val manager=NotificationManagerCompat.from(activity)
    val channelBlocked=remember(revision){Build.VERSION.SDK_INT>=26 && manager.getNotificationChannelCompat("printer")?.importance==NotificationManager.IMPORTANCE_NONE}
    val alertChannel=remember(revision){manager.getNotificationChannelCompat(SUCCESS_CHANNEL)}
    val notifications=remember(revision){manager.areNotificationsEnabled()}
    val result=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){revision++}
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){revision++}
    fun launch(vararg choices:Intent){
        for(intent in choices)if(runCatching{result.launch(intent)}.isSuccess)return
        activity.app.notice("请从系统设置中打开此选项")
    }
    fun chooseHome(){
        if(!home && Build.VERSION.SDK_INT>=29){
            val roles=activity.getSystemService(RoleManager::class.java)
            if(roles?.isRoleAvailable(RoleManager.ROLE_HOME)==true){
                launch(roles.createRequestRoleIntent(RoleManager.ROLE_HOME),Intent(Settings.ACTION_HOME_SETTINGS))
                return
            }
        }
        if(Build.VERSION.SDK_INT<24)return launch(Intent(Settings.ACTION_HOME_SETTINGS),Intent(Settings.ACTION_SETTINGS))
        launch(Intent(Settings.ACTION_HOME_SETTINGS),Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),Intent(Settings.ACTION_SETTINGS))
    }
    val details=Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$pkg"))
    fun enableNotifications(channel:String?=null){
        if(Build.VERSION.SDK_INT<26){
            launch(details)
            return
        }
        val system=Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,pkg)
        when{
            Build.VERSION.SDK_INT>=33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED &&
                !activity.getPreferences(Context.MODE_PRIVATE).getBoolean("asked_notifications",false) -> {
                activity.getPreferences(Context.MODE_PRIVATE).edit().putBoolean("asked_notifications",true).apply()
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            notifications && channel!=null -> launch(Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE,pkg).putExtra(Settings.EXTRA_CHANNEL_ID,channel),system,details)
            else -> launch(system,details)
        }
    }
    Tile(Modifier.fillMaxWidth(),compact=true){
        Row(verticalAlignment=Alignment.CenterVertically){
            Txt("常驻监控",17,White,true,Modifier.weight(1f))
            Txt(if(home)"工作台桌面" else "系统桌面",14,if(home)Mint else Muted)
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
            Action(if(home)"更换桌面" else "设为桌面",Icons.Rounded.Home,Modifier.weight(1f),click=::chooseHome)
            Action("系统设置",Icons.Rounded.Settings,Modifier.weight(1f),Blue){
                launch(Intent(Settings.ACTION_SETTINGS))
            }
        }
        SwitchRow("打印成功提醒",cfg.printSuccessAlert,onHelp={showAlertHelp=true}){enabled->
            if(activity.app.save(activity.app.config.value.copy(printSuccessAlert=enabled)) && enabled && !notifications)
                enableNotifications()
        }
        if(showAlertHelp)Sheet("打印成功提醒",{showAlertHelp=false}){
            Txt("打印成功后发送一条通知，播放系统默认通知音。暂停、取消和失败时不会提醒。",16,White,lines=4)
            Hint(if(Build.VERSION.SDK_INT>=26)"声音受手机通知音量、静音、勿扰模式和「打印成功」通知类别设置影响。关闭提醒后仍会显示常驻打印进度。"
                else "声音受手机通知音量、静音和勿扰模式影响。关闭提醒后仍会显示常驻打印进度。")
        }
        if(!notifications || channelBlocked){
            TextButton(onClick={enableNotifications("printer")}){
                Txt(if(notifications)"开启打印状态通知" else "允许工作台发送通知",15,Blue)
            }
        }
        if(cfg.printSuccessAlert && notifications && alertChannel!=null &&
            (alertChannel.importance<NotificationManager.IMPORTANCE_DEFAULT || alertChannel.sound==null)){
            TextButton(onClick={enableNotifications(SUCCESS_CHANNEL)}){
                Txt(if(alertChannel.importance==NotificationManager.IMPORTANCE_NONE)"开启打印成功通知" else "设置打印成功通知声音",15,Blue)
            }
        }
        if(!allowed)TextButton(onClick={launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),details)}){
            Txt("允许工作台不受电池优化限制",15,Blue)
        }
    }
}
