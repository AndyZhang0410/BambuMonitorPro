package com.daxiaamu.bambumonitor

import android.app.NotificationManager
import android.app.job.JobScheduler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[23],qualifiers="zh-rCN-w640dp-h360dp-land-xhdpi")
class MarshmallowTest {
    @Test fun dashboardAndUpdateJob(){
        val app=RuntimeEnvironment.getApplication() as PanelApp
        shadowOf(app.getSystemService(android.net.ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        val controller=Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity=controller.get()
        val view=activity.window.decorView
        fun frame(){
            shadowOf(Looper.getMainLooper()).idleFor(800,TimeUnit.MILLISECONDS)
            view.measure(View.MeasureSpec.makeMeasureSpec(1280,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720,View.MeasureSpec.EXACTLY))
            view.layout(0,0,1280,720)
            shadowOf(Looper.getMainLooper()).idleFor(200,TimeUnit.MILLISECONDS)
        }
        frame()
        val root=(activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup).getChildAt(0) as ViewRootForTest
        fun nodes(node:SemanticsNode):List<SemanticsNode> = listOf(node)+node.children.flatMap{nodes(it)}
        for(label in listOf("智能","设备","设置","首页")){
            val target=nodes(root.semanticsOwner.rootSemanticsNode).first {
                it.config.getOrNull(SemanticsActions.OnClick)!=null &&
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label)==true
            }
            check(target.config[SemanticsActions.OnClick].action!!.invoke())
            frame()
        }
        check(app.getSystemService(JobScheduler::class.java).allPendingJobs.any{it.id==6201})
        controller.pause().stop().destroy()
    }

    @Test fun privateInstallerSession(){
        val app=RuntimeEnvironment.getApplication() as PanelApp
        val installer=app.packageManager.packageInstaller
        val apk=java.io.File(app.cacheDir,"test.apk")
        apk.writeText("test package")
        try{
            kotlinx.coroutines.runBlocking { installMarshmallow(app,apk) }
            val session=installer.allSessions.single()
            check(session.appPackageName==app.packageName)
            val confirm=android.content.Intent("test.confirm")
            val result=android.content.Intent()
                .putExtra(android.content.pm.PackageInstaller.EXTRA_STATUS,android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION)
                .putExtra(android.content.Intent.EXTRA_INTENT,confirm)
            app.visible=true
            LegacyInstallResult().onReceive(app,result)
            check(shadowOf(app).nextStartedActivity.action==confirm.action)
            installer.abandonSession(session.sessionId)
        }finally{
            app.visible=false
            apk.delete()
        }
    }

    @Test fun successSoundWithoutChannels(){
        val app=RuntimeEnvironment.getApplication() as PanelApp
        val manager=app.getSystemService(NotificationManager::class.java)
        val printer=Printer("192.168.1.23","DEMO12345678901","12345678")
        val original=app.config.value
        try{
            app.config.value=original.copy(printer=printer,printSuccessAlert=true)
            app.notifyPrintSuccess(printer,sample.copy(state="FINISH",progress=100))
            val alert=manager.activeNotifications.single{it.id==SUCCESS_NOTIFICATION}.notification
            check(alert.sound==Settings.System.DEFAULT_NOTIFICATION_URI)
        }finally{
            manager.cancel(SUCCESS_NOTIFICATION)
            app.config.value=original
        }
    }
}
