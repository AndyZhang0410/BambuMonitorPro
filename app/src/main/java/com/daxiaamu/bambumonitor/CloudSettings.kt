package com.daxiaamu.bambumonitor

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable internal fun CloudSettingsPanel(app:PanelApp){
    val cfg by app.config.collectAsState()
    val link by app.bambu.status.collectAsState()
    val state by app.cloud.state.collectAsState()
    val scope=rememberCoroutineScope()
    var region by remember(cfg.cloudRegion){mutableStateOf(cfg.cloudRegion)}
    var email by remember(cfg.cloudEmail){mutableStateOf(cfg.cloudEmail)}
    var password by remember{mutableStateOf("")}
    var code by remember{mutableStateOf("")}
    var needCode by remember{mutableStateOf(false)}
    var message by remember{mutableStateOf("")}
    val loggedIn=cfg.cloudToken.isNotBlank()
    LaunchedEffect(Unit){if(loggedIn)scope.launch{app.cloud.loadSpools()}}
    Tile(Modifier.fillMaxWidth()){
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            Txt("拓竹云端耗材同步",17,White,true,Modifier.weight(1f))
            Switch(checked=cfg.cloudEnabled,onCheckedChange={on->app.save(cfg.copy(cloudEnabled=on))},
                enabled=loggedIn)
        }
        Txt("打印完成后将本机估算用量扣减到拓竹云端；也可在首次使用时把云端余量同步到本机。不会自动修改打印机 AMS。",14,Muted,lines=4)
        if(!loggedIn){
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                TextButton(onClick={region="china"}){Txt(if(region=="china")"● 国区" else "国区",14,if(region=="china")Mint else Muted)}
                TextButton(onClick={region="global"}){Txt(if(region=="global")"● 国际区" else "国际区",14,if(region=="global")Mint else Muted)}
            }
            Field("拓竹账号邮箱",email){email=it.trim()}
            Field(if(needCode)"邮箱 / 短信验证码" else "拓竹账号密码",if(needCode)code else password,secret=!needCode){value->
                if(needCode)code=value.filter{c->c.isDigit()}.take(8) else password=value
            }
            if(needCode)TextButton(onClick={needCode=false;code=""}){Txt("改用密码登录",14,Blue)}
            Action(if(state.busy)"处理中…" else if(needCode)"验证并登录" else "登录拓竹",Icons.Rounded.Cloud,
                Modifier.fillMaxWidth(),enabled=!state.busy && email.isNotBlank() && if(needCode)code.length>=4 else password.isNotBlank(),filled=true){
                scope.launch{
                    try{
                        when(val result=app.cloud.login(region,email,password,code)){
                            is CloudLogin.NeedCode->{needCode=true;message=result.message}
                            is CloudLogin.NeedTfa->message=result.message
                            is CloudLogin.Success->{password="";code="";needCode=false;message="登录成功"}
                        }
                    }catch(_:Exception){message=state.message}
                }
            }
        }else{
            Txt("已登录：${cfg.cloudEmail}  ·  ${if(cfg.cloudRegion=="global")"国际区" else "国区"}",14,Mint,lines=2)
            TextButton(onClick={
                app.save(cfg.copy(cloudToken="",cloudEnabled=false,cloudBindings=emptyMap()))
                password="";message="已退出拓竹账号"
            }){Txt("退出登录",14,Amber)}
            val spools=link.report.slots
            if(spools.isNotEmpty()){
                PanelDivider()
                Txt("料卷绑定",15,White,true)
                Txt("手动绑定优先；未绑定时按云端打印机、AMS 和槽位自动匹配。换卷后请确认绑定。",13,Muted,lines=3)
                spools.forEach{spool->
                    val key=app.cloud.bindingKey(cfg.printer,spool.stockKey)
                    val manual=cfg.cloudBindings[key]
                    val automatic=if(manual==null)app.cloud.autoMatch(cfg.printer,spool,state.spools) else null
                    val selected=manual ?: automatic?.id
                    var expanded by remember{ mutableStateOf(false) }
                    Box(Modifier.fillMaxWidth()){
                        TextButton(onClick={expanded=true},enabled=state.spools.isNotEmpty()){
                            Txt("${slotName(spool.number)} ${spool.displayLabel} → "+
                                (state.spools.firstOrNull{it.id==selected}?.label ?: "选择云端耗材"),13,
                                if(selected!=null)Mint else Amber,lines=2)
                        }
                        if(automatic!=null)Txt("已按云端槽位自动匹配",12,Muted)
                        DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}){
                            state.spools.forEach{cloud->
                                DropdownMenuItem(text={Txt(cloud.label,13,White,lines=2)},
                                    onClick={app.cloud.bind(cfg.printer,spool.stockKey,cloud.id);expanded=false})
                            }
                        }
                    }
                }
            }else Txt("连接打印机后可绑定本地料卷。",13,Muted)
        }
        if(message.isNotEmpty())Txt(message,14,if(message.contains("成功") || message.contains("已"))Mint else Amber,lines=4)
        if(state.message.isNotEmpty())Txt(state.message,14,Muted,lines=4)
        if(loggedIn){
            Action("云端同步到本地",Icons.Rounded.CloudDownload,Modifier.fillMaxWidth(),Mint,
                !state.busy && link.online){scope.launch{
                    try{app.cloud.syncToLocal()}catch(_:Exception){}
                }}
            Txt("用于首次使用或校准：按手动绑定 / 云端槽位匹配，把云端克数与备注写入本机耗材记录。",12,Muted,lines=3)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                Action("刷新耗材",Icons.Rounded.Refresh,Modifier.weight(1f),Blue,!state.busy){scope.launch{app.cloud.loadSpools()}}
                Action("重试同步",Icons.Rounded.Sync,Modifier.weight(1f),Blue,!state.busy){scope.launch{app.cloud.retry()}}
            }
            Txt("待同步记录：${state.pending} 条",13,if(state.pending>0)Amber else Muted)
        }
        Hint("使用拓竹社区非公开接口，由拓竹接口变化可能导致失效。Token 使用应用现有的 Android Keystore 加密保存。不要同时在 yuliang 中重复记录同一任务。")
    }
}
