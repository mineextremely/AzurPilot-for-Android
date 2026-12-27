import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show Icons;
import 'package:prism_ui/prism_ui.dart' as p;
import 'fl_ui/fl_ui.dart' as fl;
import 'host.dart';
import 'l10n.dart';
import 'dashboard_kit.dart';
import 'press_buttons.dart';

String backendLabel(AppLocalizations l, Object? value) => switch(value) {
  'droidspaces' => l.runtimeBackendDroidspaces, 'proot' => l.runtimeBackendProot, _ => l.runtimeBackendAuto,
};
class RuntimeBackendPage extends StatefulWidget {
  final Host host;
  const RuntimeBackendPage({super.key, required this.host});
  @override State<RuntimeBackendPage> createState() => _BackendState();
}
class _BackendState extends State<RuntimeBackendPage> {
  bool checking = false, expanded = false, switching = false;
  Map? latest;
  Future<void> check() async {
    setState(() => checking = true);
    try { latest = await widget.host.callQuiet('checkRuntimeBackend') as Map; }
    catch (_) { latest = {'status':'failed'}; }
    finally { if(mounted) setState(() => checking = false); }
  }
  @override Widget build(BuildContext context) {
    final host = widget.host;
    final l = AppLocalizations.of(context);
    final cs = p.Theme.of(context).colorScheme;
    final locale = Localizations.localeOf(context);
    String t(String cn,String tw,String en,String ja) => switch(locale.languageCode){'zh'=>locale.scriptCode=='Hant'||locale.countryCode=='TW'?tw:cn,'ja'=>ja,_=>en};
    return fl.Scaffold(title:l.runtimeBackendLabel,body:ListenableBuilder(listenable:host,builder:(context,_){
      final s = host.state;
      final policy = s['runtimeBackend'] ?? 'auto';
      final active = s['activeBackend'];
      final report = latest ?? (s['backendReport'] as Map?) ?? const {};
      final running = s['runtime']=='running';
      final busy = checking || switching || !host.local || s['busy']==true || s['runtime']=='starting' || (s['updates'] as Map?)?['busy']==true || (s['hotUpdate'] as Map?)?['busy']==true;
      final status = switch(report['status']){
        'ready'=>t('可用','可用','Available','利用可能'),
        'missing'=>t('未找到 Droidspaces','找不到 Droidspaces','Droidspaces not found','Droidspaces が見つかりません'),
        'denied'=>t('未获得 Root 权限','未取得 Root 權限','Root access unavailable','Root 権限なし'),
        'unsupported'=>t('缺少必需项','缺少必要項目','Missing requirements','必須項目が不足'),
        'failed'=>t('检测失败','檢測失敗','Check failed','確認失敗'),
        _=>t('尚未检测','尚未檢測','Not checked','未確認'),
      };
      final modes = <String,String>{'auto':l.runtimeBackendHint,
        'droidspaces':t('仅使用容器。启动失败时显示错误，不自动回退。','僅使用容器。啟動失敗時顯示錯誤，不自動回退。','Container only. Show startup errors without falling back.','コンテナのみ。起動に失敗しても切り替えません。'),
        'proot':t('无需 Root，跳过容器检测。','無需 Root，略過容器檢測。','Skip container checks. No root required.','Root 不要。コンテナの確認を省略します。')};
      final restart=t('切换会暂停任务并重启运行环境。','切換會暫停任務並重新啟動執行環境。','Switching pauses tasks and restarts the runtime.','切り替えるとタスクを一時停止し、ランタイムを再起動します。');
      Future<void> choose(String id) async {
        if(busy || policy==id) return;
        if(running && await p.showFloatingDialog<bool>(context:context,child:Builder(builder:(ctx)=>p.AlertDialog(title:backendLabel(l,id),child:Text(restart),actions:[
          AppTextButton(onPressed:()=>Navigator.pop(ctx,false),child:Text(l.cancel)),
          AppTextButton(onPressed:()=>Navigator.pop(ctx,true),child:Text(l.restartLocalRuntime)),
        ])))!=true) return;
        if(!mounted || !host.local || host.state['busy']==true) return;
        setState(()=>switching=true);
        try {await host.command('setRuntimeBackend',{'value':id});} finally {if(mounted)setState((){switching=false; latest=null;});}
      }
      const keys=['kernel_version','pid_ns','mnt_ns','uts_ns','ipc_ns','pivot_root','procfs','sysfs','seccomp'];
      final kernel = t('内核兼容性','核心相容性','Kernel compatibility','カーネル互換性');
      final count=keys.where((k)=>report[k]==1).length;
      final options=p.generateSection(title:t('启动策略','啟動策略','Startup policy','起動方法'),items:[
        for(final e in modes.entries) fl.ListItem(title:Text(backendLabel(l,e.key)),subtitle:Text(e.value),
          trailing:policy==e.key?Icon(Icons.check_rounded,color:cs.primary,size:22):null,onTap:busy||policy==e.key?null:()=>choose(e.key)),
      ]);
      final diagnostics=p.generateSection(title:'Droidspaces',footer:t('检测可能请求 Root 授权，不会切换后端。','檢測可能要求 Root 授權，不會切換後端。','Checking may request root access. It does not switch backends.','確認時に Root 権限を求める場合があります。バックエンドは変わりません。'),items:[
        fl.ListItem(title:Text(status),subtitle:report['version']==null?null:Text([report['version'],report['mode']].whereType<String>().join(' · ')),
          trailing: checking?p.ActivityIndicator(size:18):AppTextButton(onPressed:busy?null:check,child:Text(t('检测','檢測','Check','確認')))),
        if(report['authorized']==true) fl.ListItem(title:const Text('Root'),trailing:Icon(Icons.check_circle_rounded,color:cs.primary,size:20)),
        if(report['requirements_met']!=null) ...[
          fl.ListItem(title:Text(kernel),trailing:Row(mainAxisSize:MainAxisSize.min,children:[Text('$count / ${keys.length}'),Icon(expanded?Icons.expand_less:Icons.expand_more)]),onTap:()=>setState(()=>expanded=!expanded)),
          if(expanded) for(final k in keys) fl.ListItem(title:Text(k),trailing:report[k]==null?const Text('—'):Icon(report[k]==1?Icons.check_rounded:Icons.error_outline_rounded,size:18,color:report[k]==1?cs.primary:cs.error)),
        ],
      ]);
      const gap=SizedBox(height:16);
      return ListView(padding:fl.pageListPadding(context).add(const EdgeInsets.only(top:18)),children:[
        DashCard(child:Row(children:[Icon(Icons.layers_outlined,color:cs.primary),const SizedBox(width:12),Expanded(child:Text(t('当前后端','目前後端','Active backend','使用中'))),Text(active!=null?backendLabel(l,active):s['runtime']=='starting'?l.statusStarting:running?'—':l.statusNotRunning,style:TextStyle(color:cs.primary,fontWeight:FontWeight.w600))])),gap,
        LayoutBuilder(builder:(_,box)=>box.maxWidth>=740?Row(crossAxisAlignment:CrossAxisAlignment.start,children:[Expanded(child:options),const SizedBox(width:18),Expanded(child:diagnostics)]):Column(crossAxisAlignment:CrossAxisAlignment.stretch,children:[options,gap,diagnostics])),
      ]);
    }));
  }
}
