// SPDX-License-Identifier: MIT
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const MethodChannel _channel = MethodChannel('com.cui.self_monitor/native');

void main() {
  runApp(const MonitorApp());
}

class MonitorApp extends StatelessWidget {
  const MonitorApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: '设备监测',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorSchemeSeed: const Color(0xFF5b7fd6),
        useMaterial3: true,
      ),
      home: const HomePage(),
    );
  }
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> {
  final TextEditingController _urlCtrl = TextEditingController();
  final TextEditingController _tokenCtrl = TextEditingController();
  final TextEditingController _nameCtrl = TextEditingController();
  final TextEditingController _ignoreCtrl = TextEditingController();
  final TextEditingController _manualCtrl = TextEditingController();
  final TextEditingController _dTitleCtrl = TextEditingController();
  final TextEditingController _dSummaryCtrl = TextEditingController();
  final TextEditingController _dContentCtrl = TextEditingController();

  Map<String, dynamic> _cfg = {};
  Map<String, dynamic> _status = {};
  Map<String, dynamic> _perms = {};
  Map<String, dynamic> _dashboard = {};
  List<dynamic> _notifs = [];
  int _unread = 0;
  Map<String, dynamic>? _notifComments;
  List<dynamic> _drafts = [];
  List<dynamic> _geos = [];
  List<dynamic> _shareQueue = [];
  List<dynamic> _draftQueue = [];

  Timer? _timer;
  int _tick = 0;
  bool _busy = false;
  bool _refreshingStatus = false;
  bool _checkingPending = false;
  int _tab = 0;
  int? _editingDraftId;
  String? _editingDraftUid;


  @override
  void initState() {
    super.initState();
    _loadAll();
    _timer = Timer.periodic(const Duration(seconds: 1), (_) => _onTick());
  }

  @override
  void dispose() {
    _timer?.cancel();
    _urlCtrl.dispose();
    _tokenCtrl.dispose();
    _nameCtrl.dispose();
    _ignoreCtrl.dispose();
    _manualCtrl.dispose();
    _dTitleCtrl.dispose();
    _dSummaryCtrl.dispose();
    _dContentCtrl.dispose();
    super.dispose();
  }

  Future<void> _onTick() async {
    if (!mounted) return;
    _tick++;
    _refreshStatus();
    _checkPending();
    if (_tick % 5 == 0) _refreshPerms();
    if (_tick % 10 == 0) {
      _loadDashboard();
      if (_draftQueue.isNotEmpty) _flushDraftQueue(silent: true);
    }
    if (_tick % 8 == 0 && _tab == 1) _loadNotifications();
    if (_tick % 10 == 0 && _tab == 2) _loadDrafts();
  }

  Future<dynamic> _invoke(String method, [Map<String, dynamic>? args]) async {
    try {
      return await _channel.invokeMethod(method, args);
    } on PlatformException catch (e) {
      _snack('${e.message ?? e.code}');
      return null;
    } on MissingPluginException {
      _snack('原生接口不可用');
      return null;
    }
  }

  void _snack(String msg) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).hideCurrentSnackBar();
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(msg)));
  }

  Future<Map<String, dynamic>> _api(String method, String path, [Map<String, dynamic>? body]) async {
    final res = await _invoke('apiRequest', {
      'method': method,
      'path': path,
      if (body != null) 'body': body,
    });
    if (res is Map) return Map<String, dynamic>.from(res);
    return {'ok': false, 'status': 0, 'error': '原生接口不可用'};
  }

  Future<void> _loadAll() async {
    await _loadConfig();
    await Future.wait([
      _refreshStatus(force: true),
      _refreshPerms(),
      _loadDashboard(),
      _loadNotifications(),
      _loadDrafts(),
      _loadGeofences(),
      _loadQueues(),
    ]);
    _checkPending();
  }

  Future<void> _loadConfig() async {
    final res = await _invoke('getConfig');
    if (res is Map) {
      final m = Map<String, dynamic>.from(res);
      _cfg = m;
      _urlCtrl.text = (m['server_url'] ?? '') as String;
      _tokenCtrl.text = (m['token'] ?? '') as String;
      _nameCtrl.text = (m['device_name'] ?? '') as String;
      _ignoreCtrl.text = (m['ignore_packages'] ?? '') as String;
      _manualCtrl.text = (m['manual_status'] ?? '') as String;
    }
  }

  Future<void> _refreshStatus({bool force = false}) async {
    if (_refreshingStatus) return;
    _refreshingStatus = true;
    try {
      final s = await _invoke('getStatus');
      final p = force ? await _invoke('getPermissions') : null;
      if (!mounted) return;
      setState(() {
        if (s is Map) _status = Map<String, dynamic>.from(s);
        if (p is Map) _perms = Map<String, dynamic>.from(p);
      });
    } finally {
      _refreshingStatus = false;
    }
  }

  Future<void> _refreshPerms() async {
    final p = await _invoke('getPermissions');
    if (!mounted) return;
    if (p is Map) setState(() => _perms = Map<String, dynamic>.from(p));
  }

  Future<void> _run(Future<void> Function() action) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await action();
    } finally {
      if (mounted) setState(() => _busy = false);
      await _refreshStatus(force: true);
    }
  }

  Future<void> _loadDashboard() async {
    final res = await _api('GET', '/api/v1/owner/dashboard');
    if (!mounted) return;
    if (res['ok'] == true && res['data'] is Map) {
      setState(() => _dashboard = Map<String, dynamic>.from(res['data'] as Map));
    }
  }

  Future<void> _loadNotifications() async {
    final res = await _api('GET', '/api/v1/owner/notifications?limit=60');
    if (!mounted) return;
    if (res['ok'] == true && res['data'] is Map) {
      final d = Map<String, dynamic>.from(res['data'] as Map);
      setState(() {
        _notifs = d['notifications'] is List ? List<dynamic>.from(d['notifications'] as List) : [];
        _unread = (d['unread_count'] is num) ? (d['unread_count'] as num).toInt() : 0;
        _notifComments = d['comments'] is Map ? Map<String, dynamic>.from(d['comments'] as Map) : null;
      });
    }
  }

  Future<void> _markRead(List<int> ids, {bool all = false}) async {
    final res = await _api('POST', '/api/v1/owner/notifications/read', {
      'ids': ids,
      'all': all,
    });
    if (res['ok'] == true) await _loadNotifications();
  }

  Future<void> _loadDrafts() async {
    final res = await _api('GET', '/api/v1/owner/drafts');
    if (!mounted) return;
    if (res['ok'] == true && res['data'] is Map) {
      final d = Map<String, dynamic>.from(res['data'] as Map);
      setState(() => _drafts = d['drafts'] is List ? List<dynamic>.from(d['drafts'] as List) : []);
    }
  }

  Future<void> _loadGeofences() async {
    final res = await _api('GET', '/api/v1/owner/geofences');
    if (!mounted) return;
    if (res['ok'] == true && res['data'] is Map) {
      final d = Map<String, dynamic>.from(res['data'] as Map);
      setState(() => _geos = d['geofences'] is List ? List<dynamic>.from(d['geofences'] as List) : []);
    }
  }

  Future<void> _loadQueues() async {
    final share = await _invoke('getShareQueue');
    final draft = await _invoke('getDraftQueue');
    if (!mounted) return;
    setState(() {
      _shareQueue = share is List ? List<dynamic>.from(share) : [];
      _draftQueue = draft is List ? List<dynamic>.from(draft) : [];
    });
  }

  // ---------------- pending share / route ----------------
  Future<void> _checkPending() async {
    if (_checkingPending) return;
    _checkingPending = true;
    try {
      final route = await _invoke('getPendingRoute');
      if (route is String && route.isNotEmpty && mounted) {
        if (route == 'quick_record') {
          setState(() => _tab = 2);
          _openDraftEditor(null);
        } else if (route == 'notifications') {
          setState(() => _tab = 1);
          _loadNotifications();
        }
      }
      final share = await _invoke('getPendingShare');
      if (share is Map && mounted) {
        final m = Map<String, dynamic>.from(share);
        await Future<void>.delayed(const Duration(milliseconds: 250));
        if (!mounted) return;
        if (m['type'] == 'image' && (m['imagePath'] ?? '').toString().isNotEmpty) {
          _openImageShareSheet(m['imagePath'].toString());
        } else if (m['type'] == 'text') {
          setState(() => _tab = 2);
          _openDraftEditor(null, prefillContent: (m['text'] ?? '').toString());
        }
      }
    } finally {
      _checkingPending = false;
    }
  }

  void _openImageShareSheet(String path) {
    final titleCtrl = TextEditingController();
    final descCtrl = TextEditingController();
    final albumCtrl = TextEditingController();
    bool uploading = false;
    String? tip;
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setSheet) {
          Future<void> doUpload() async {
            if (uploading) return;
            setSheet(() { uploading = true; tip = null; });
            final res = await _invoke('uploadSharedImage', {
              'imagePath': path,
              'title': titleCtrl.text.trim(),
              'description': descCtrl.text.trim(),
              'album': albumCtrl.text.trim(),
            });
            if (!ctx.mounted) return;
            final m = res is Map ? Map<String, dynamic>.from(res) : <String, dynamic>{};
            setSheet(() {
              uploading = false;
              tip = (m['message'] ?? (m['ok'] == true ? '上传成功' : '上传失败')).toString();
            });
            await _loadQueues();
            if (m['ok'] == true) {
              _snack('已上传到照片墙');
              if (ctx.mounted) Navigator.of(ctx).pop();
            } else {
              _snack(tip ?? '上传失败');
            }
          }

          return Padding(
            padding: EdgeInsets.only(bottom: MediaQuery.of(ctx).viewInsets.bottom),
            child: SingleChildScrollView(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  const Text('分享图片到照片墙', style: TextStyle(fontSize: 18, fontWeight: FontWeight.bold)),
                  const SizedBox(height: 10),
                  ClipRRect(
                    borderRadius: BorderRadius.circular(12),
                    child: Image.file(File(path), height: 160, fit: BoxFit.contain, errorBuilder: (_, __, ___) => const SizedBox(height: 80, child: Center(child: Text('无法预览图片')))),
                  ),
                  const SizedBox(height: 10),
                  TextField(controller: titleCtrl, maxLength: 80, decoration: const InputDecoration(labelText: '标题（可选）', border: OutlineInputBorder())),
                  TextField(controller: descCtrl, maxLength: 300, decoration: const InputDecoration(labelText: '描述（可选）', border: OutlineInputBorder())),
                  const SizedBox(height: 8),
                  TextField(controller: albumCtrl, maxLength: 60, decoration: const InputDecoration(labelText: '相册 / 画廊名称（可选）', border: OutlineInputBorder())),
                  if (tip != null) Padding(padding: const EdgeInsets.only(top: 8), child: Text(tip!, style: const TextStyle(color: Colors.orange))),
                  const SizedBox(height: 10),
                  Row(children: [
                    Expanded(
                      child: OutlinedButton(
                        onPressed: uploading ? null : () { File(path).delete().catchError((_) => File(path)).ignore(); Navigator.of(ctx).pop(); },
                        child: const Text('取消'),
                      ),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: FilledButton.icon(
                        onPressed: uploading ? null : doUpload,
                        icon: uploading ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)) : const Icon(Icons.cloud_upload),
                        label: Text(uploading ? '上传中…' : '上传到照片墙'),
                      ),
                    ),
                  ]),
                  const SizedBox(height: 6),
                  const Text('断网时会自动加入本地待上传队列，恢复网络后在「设置」中重试或自动补传。', style: TextStyle(fontSize: 12, color: Colors.grey)),
                ],
              ),
            ),
          );
        },
      ),
    ).whenComplete(() {
      titleCtrl.dispose(); descCtrl.dispose(); albumCtrl.dispose();
    });
  }

  // ---------------- drafts ----------------
  void _openDraftEditor(Map<String, dynamic>? draft, {String? prefillContent}) {
    _editingDraftId = draft == null ? null : (draft['id'] is num ? (draft['id'] as num).toInt() : int.tryParse('${draft['id']}'));
    _editingDraftUid = draft == null ? null : (draft['client_uid'] ?? '').toString();
    _dTitleCtrl.text = draft == null ? '' : (draft['title'] ?? '').toString();
    _dSummaryCtrl.text = draft == null ? '' : (draft['summary'] ?? '').toString();
    _dContentCtrl.text = prefillContent ?? (draft == null ? '' : (draft['content'] ?? '').toString());
    String? err;
    bool saving = false;
    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setSheet) {
          Future<void> save() async {
            if (saving) return;
            final content = _dContentCtrl.text;
            final title = _dTitleCtrl.text.trim();
            if (title.isEmpty && content.trim().isEmpty) {
              setSheet(() => err = '写点内容或标题再保存');
              return;
            }
            setSheet(() { saving = true; err = null; });
            final uid = (_editingDraftUid != null && _editingDraftUid!.isNotEmpty)
                ? _editingDraftUid!
                : 'm${DateTime.now().millisecondsSinceEpoch}';
            final payload = {
              'title': title,
              'summary': _dSummaryCtrl.text.trim(),
              'content': content,
              'client_uid': uid,
            };
            final res = _editingDraftId == null
                ? await _api('POST', '/api/v1/owner/drafts', payload)
                : await _api('PUT', '/api/v1/owner/drafts/$_editingDraftId', payload);
            if (!ctx.mounted) return;
            if (res['ok'] == true) {
              setSheet(() => saving = false);
              Navigator.of(ctx).pop();
              _snack('已保存到草稿箱');
              _loadDrafts();
              _loadDashboard();
            } else {
              final status = res['status'] is num ? (res['status'] as num).toInt() : 0;
              final transient = status == 0 || status >= 500 || status == 401 || status == 429;
              if (transient && _editingDraftId == null) {
                await _invoke('enqueueDraftQueue', {
                  'uid': uid,
                  'title': title,
                  'summary': _dSummaryCtrl.text.trim(),
                  'content': content,
                  'error': (res['error'] ?? '网络不可用').toString(),
                });
                await _loadQueues();
                if (ctx.mounted) Navigator.of(ctx).pop();
                _snack('网络不可用，已保存到本地待同步队列');
              } else {
                setSheet(() { saving = false; err = (res['error'] ?? '保存失败').toString(); });
              }
            }
          }

          return Padding(
            padding: EdgeInsets.only(bottom: MediaQuery.of(ctx).viewInsets.bottom),
            child: SingleChildScrollView(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(_editingDraftId == null ? '快速记录（保存为文章草稿）' : '编辑草稿',
                      style: const TextStyle(fontSize: 18, fontWeight: FontWeight.bold)),
                  const SizedBox(height: 8),
                  const Text('这里保存到网站文章草稿箱（不是短动态）；发布请在网页控制台「草稿箱」中操作。',
                      style: TextStyle(fontSize: 12, color: Colors.grey)),
                  const SizedBox(height: 10),
                  TextField(controller: _dTitleCtrl, maxLength: 120, decoration: const InputDecoration(labelText: '标题（可留空，自动取首行）', border: OutlineInputBorder())),
                  TextField(controller: _dSummaryCtrl, maxLength: 300, decoration: const InputDecoration(labelText: '摘要（可选）', border: OutlineInputBorder())),
                  const SizedBox(height: 8),
                  TextField(controller: _dContentCtrl, maxLines: 8, decoration: const InputDecoration(labelText: '正文（支持简单 Markdown）', border: OutlineInputBorder(), alignLabelWithHint: true)),
                  if (err != null) Padding(padding: const EdgeInsets.only(top: 8), child: Text(err!, style: const TextStyle(color: Colors.red))),
                  const SizedBox(height: 10),
                  Row(children: [
                    Expanded(child: OutlinedButton(onPressed: saving ? null : () => Navigator.of(ctx).pop(), child: const Text('取消'))),
                    const SizedBox(width: 10),
                    Expanded(
                      child: FilledButton.icon(
                        onPressed: saving ? null : save,
                        icon: saving ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)) : const Icon(Icons.save),
                        label: Text(saving ? '保存中…' : '保存草稿'),
                      ),
                    ),
                  ]),
                ],
              ),
            ),
          );
        },
      ),
    ).whenComplete(() {
      _editingDraftId = null;
      _editingDraftUid = null;
    });
  }

  Future<void> _deleteDraft(int id) async {
    final res = await _api('DELETE', '/api/v1/owner/drafts/$id');
    if (res['ok'] == true) {
      _snack('已删除草稿');
      _loadDrafts();
      _loadDashboard();
    } else {
      _snack((res['error'] ?? '删除失败').toString());
    }
  }

  Future<void> _flushDraftQueue({bool silent = false}) async {
    if (_draftQueue.isEmpty) return;
    final remaining = <dynamic>[];
    int synced = 0;
    for (final raw in List<dynamic>.from(_draftQueue)) {
      if (raw is! Map) continue;
      final m = Map<String, dynamic>.from(raw);
      final res = await _api('POST', '/api/v1/owner/drafts', {
        'title': (m['title'] ?? '').toString(),
        'summary': (m['summary'] ?? '').toString(),
        'content': (m['content'] ?? '').toString(),
        'client_uid': (m['uid'] ?? '').toString(),
      });
      final status = res['status'] is num ? (res['status'] as num).toInt() : 0;
      if (res['ok'] == true) {
        synced++;
        await _invoke('removeDraftQueue', {'uid': (m['uid'] ?? '').toString()});
      } else if (status >= 400 && status < 500 && status != 401 && status != 429) {
        await _invoke('removeDraftQueue', {'uid': (m['uid'] ?? '').toString()});
      } else {
        await _invoke('enqueueDraftQueue', {
          'uid': (m['uid'] ?? '').toString(),
          'title': (m['title'] ?? '').toString(),
          'summary': (m['summary'] ?? '').toString(),
          'content': (m['content'] ?? '').toString(),
          'error': (res['error'] ?? '网络不可用').toString(),
        });
        remaining.add(raw);
      }
    }
    await _loadQueues();
    if (synced > 0) {
      if (!silent) _snack('已同步 $synced 篇本地草稿');
      _loadDrafts();
      _loadDashboard();
    }
  }

  // ---------------- pairing / config ----------------
  Future<void> _pairWith(String api, String code) async {
    final res = await _invoke('pairDevice', {
      'api': api.trim(),
      'code': code.trim(),
      'name': _nameCtrl.text.trim(),
    });
    if (!mounted) return;
    final m = res is Map ? Map<String, dynamic>.from(res) : <String, dynamic>{};
    if (m['ok'] == true) {
      await _loadConfig();
      if (_status['running'] == true) {
        await _invoke('stopMonitor');
        await Future<void>.delayed(const Duration(milliseconds: 400));
        await _invoke('startMonitor');
      }
      await _refreshStatus(force: true);
      setState(() {});
      _snack('配对成功：${m['name'] ?? ''}，已自动填入服务器和令牌');
    } else {
      _snack('配对失败：${m['error'] ?? '请检查配对码或服务器地址'}');
    }
  }

  Future<void> _scanPair() async {
    final res = await _invoke('scanQrCode');
    if (!mounted) return;
    if (res is Map && res['ok'] == true) {
      final text = (res['text'] ?? '').toString().trim();
      String api = _urlCtrl.text.trim();
      String code = text;
      try {
        final j = jsonDecode(text);
        if (j is Map && j['type'] == 'cxm-pair') {
          api = (j['api'] ?? api).toString();
          code = (j['code'] ?? '').toString();
        }
      } catch (_) {}
      if (code.isEmpty) {
        _snack('二维码内容无法识别');
        return;
      }
      if (api.isEmpty) {
        _snack('请先在下方填写服务器地址');
        return;
      }
      await _pairWith(api, code);
    } else if (res is Map && res['error'] != null) {
      _snack(res['error'].toString());
    }
  }

  void _showManualPairDialog() {
    final apiCtrl = TextEditingController(text: _urlCtrl.text.trim());
    final codeCtrl = TextEditingController();
    showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('手动配对'),
        content: Column(mainAxisSize: MainAxisSize.min, children: [
          TextField(controller: apiCtrl, decoration: const InputDecoration(labelText: '服务器 API 地址', hintText: 'https://api.example.com')),
          TextField(controller: codeCtrl, textCapitalization: TextCapitalization.characters, decoration: const InputDecoration(labelText: '一次性配对码', hintText: '8 位配对码')),
          const SizedBox(height: 8),
          const Text('配对码在控制台「设备」页生成，10 分钟内有效、仅可用一次。', style: TextStyle(fontSize: 12, color: Colors.grey)),
        ]),
        actions: [
          TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('取消')),
          FilledButton(
            onPressed: () async {
              final api = apiCtrl.text.trim();
              final code = codeCtrl.text.trim();
              Navigator.of(ctx).pop();
              if (api.isEmpty || code.isEmpty) {
                _snack('请填写服务器地址和配对码');
                return;
              }
              await _pairWith(api, code);
            },
            child: const Text('配对'),
          ),
        ],
      ),
    ).whenComplete(() { apiCtrl.dispose(); codeCtrl.dispose(); });
  }

  Future<void> _saveConfig() async {
    final wasRunning = _status['running'] == true;
    await _invoke('saveConfig', {
      'server_url': _urlCtrl.text.trim(),
      'token': _tokenCtrl.text.trim(),
      'device_name': _nameCtrl.text.trim(),
      'ignore_packages': _ignoreCtrl.text,
    });
    if (wasRunning) {
      await _invoke('stopMonitor');
      await Future<void>.delayed(const Duration(milliseconds: 400));
      await _invoke('startMonitor');
    }
    await _loadConfig();
    _snack('配置已保存');
  }

  Future<void> _savePrivacy(Map<String, dynamic> patch) async {
    await _invoke('savePrivacySettings', patch);
    await _loadConfig();
    if (patch.containsKey('manual_status')) _manualCtrl.text = (patch['manual_status'] ?? '').toString();
    await _refreshStatus(force: true);
    _snack('隐私设置已保存');
  }

  Future<void> _setPaused(String mode, [int minutes = 0]) async {
    await _invoke('setPaused', {'mode': mode, 'minutes': minutes});
    await _refreshStatus(force: true);
    _snack(mode == 'resume' ? '已恢复共享' : '已暂停共享');
  }

  void _showScheduleDialog() {
    bool enabled = _cfg['schedule_enabled'] == true;
    int startMin = (_cfg['schedule_start_min'] is num) ? (_cfg['schedule_start_min'] as num).toInt() : 420;
    int endMin = (_cfg['schedule_end_min'] is num) ? (_cfg['schedule_end_min'] as num).toInt() : 1380;
    String fmt(int m) => '${(m ~/ 60).toString().padLeft(2, '0')}:${(m % 60).toString().padLeft(2, '0')}';
    showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setDlg) {
          Future<void> pick(bool isStart) async {
            final cur = isStart ? startMin : endMin;
            final picked = await showTimePicker(
              context: ctx,
              initialTime: TimeOfDay(hour: cur ~/ 60, minute: cur % 60),
            );
            if (picked != null) {
              setDlg(() {
                final v = picked.hour * 60 + picked.minute;
                if (isStart) startMin = v; else endMin = v;
              });
            }
          }
          return AlertDialog(
            title: const Text('共享时段'),
            content: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
              SwitchListTile(
                contentPadding: EdgeInsets.zero,
                title: const Text('仅在设定时段内共享'),
                value: enabled,
                onChanged: (v) => setDlg(() => enabled = v),
              ),
              ListTile(contentPadding: EdgeInsets.zero, title: const Text('开始时间'), trailing: TextButton(onPressed: () => pick(true), child: Text(fmt(startMin)))),
              ListTile(contentPadding: EdgeInsets.zero, title: const Text('结束时间'), trailing: TextButton(onPressed: () => pick(false), child: Text(fmt(endMin)))),
              const Text('时段之外自动暂停上传应用/位置/媒体；支持跨午夜（如 22:00–07:00）。', style: TextStyle(fontSize: 12, color: Colors.grey)),
            ]),
            actions: [
              TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('取消')),
              FilledButton(
                onPressed: () async {
                  Navigator.of(ctx).pop();
                  await _savePrivacy({
                    'schedule_enabled': enabled,
                    'schedule_start_min': startMin,
                    'schedule_end_min': endMin,
                  });
                },
                child: const Text('保存'),
              ),
            ],
          );
        },
      ),
    );
  }

  // ---------------- geofence ----------------
  void _showGeofenceDialog([Map<String, dynamic>? fence]) {
    final nameCtrl = TextEditingController(text: fence == null ? '' : (fence['name'] ?? '').toString());
    final latCtrl = TextEditingController(text: fence == null ? '' : '${fence['lat']}');
    final lonCtrl = TextEditingController(text: fence == null ? '' : '${fence['lon']}');
    final radiusCtrl = TextEditingController(text: fence == null ? '150' : '${fence['radius_m'] ?? 150}');
    bool pub = fence != null && fence['public_label'] == true;
    String? err;
    showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setDlg) {
          Future<void> useCurrent() async {
            final res = await _invoke('getLastLocation');
            if (res is Map && res['ok'] == true) {
              setDlg(() {
                latCtrl.text = (res['lat'] as num).toStringAsFixed(6);
                lonCtrl.text = (res['lon'] as num).toStringAsFixed(6);
              });
            } else {
              setDlg(() => err = '暂无最近定位，请确认已授予定位权限');
            }
          }
          Future<void> save() async {
            final name = nameCtrl.text.trim();
            final lat = double.tryParse(latCtrl.text.trim());
            final lon = double.tryParse(lonCtrl.text.trim());
            final radius = double.tryParse(radiusCtrl.text.trim()) ?? 150;
            if (name.isEmpty || lat == null || lon == null) {
              setDlg(() => err = '请填写名称和有效经纬度');
              return;
            }
            final payload = {'name': name, 'lat': lat, 'lon': lon, 'radius_m': radius, 'public_label': pub};
            final res = fence == null
                ? await _api('POST', '/api/v1/owner/geofences', payload)
                : await _api('PUT', '/api/v1/owner/geofences/${fence['id']}', payload);
            if (res['ok'] == true) {
              if (ctx.mounted) Navigator.of(ctx).pop();
              _snack('地点已保存');
              _loadGeofences();
            } else if (ctx.mounted) {
              setDlg(() => err = (res['error'] ?? '保存失败').toString());
            }
          }
          return AlertDialog(
            title: Text(fence == null ? '添加地点' : '编辑地点'),
            content: SingleChildScrollView(
              child: Column(mainAxisSize: MainAxisSize.min, children: [
                TextField(controller: nameCtrl, maxLength: 60, decoration: const InputDecoration(labelText: '名称（家 / 学校 / 公司）')),
                Row(children: [
                  Expanded(child: TextField(controller: latCtrl, keyboardType: const TextInputType.numberWithOptions(decimal: true, signed: true), decoration: const InputDecoration(labelText: '纬度'))),
                  const SizedBox(width: 8),
                  Expanded(child: TextField(controller: lonCtrl, keyboardType: const TextInputType.numberWithOptions(decimal: true, signed: true), decoration: const InputDecoration(labelText: '经度'))),
                ]),
                TextField(controller: radiusCtrl, keyboardType: TextInputType.number, decoration: const InputDecoration(labelText: '半径（米，20–5000）')),
                SwitchListTile(contentPadding: EdgeInsets.zero, title: const Text('允许公开展示地点标签'), subtitle: const Text('默认只公开城市级位置'), value: pub, onChanged: (v) => setDlg(() => pub = v)),
                Align(alignment: Alignment.centerLeft, child: TextButton.icon(onPressed: useCurrent, icon: const Icon(Icons.my_location), label: const Text('使用当前位置'))),
                if (err != null) Text(err!, style: const TextStyle(color: Colors.red)),
              ]),
            ),
            actions: [
              TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('取消')),
              FilledButton(onPressed: save, child: const Text('保存')),
            ],
          );
        },
      ),
    ).whenComplete(() { nameCtrl.dispose(); latCtrl.dispose(); lonCtrl.dispose(); radiusCtrl.dispose(); });
  }
  // ---------------- UI helpers ----------------
  String _fmtTs(dynamic v) {
    final n = (v is num) ? v.toInt() : 0;
    if (n <= 0) return '—';
    final dt = DateTime.fromMillisecondsSinceEpoch(n * 1000);
    String two(int x) => x.toString().padLeft(2, '0');
    return '${dt.month}-${two(dt.day)} ${two(dt.hour)}:${two(dt.minute)}:${two(dt.second)}';
  }

  Widget _section(String title, List<Widget> children, {Widget? trailing}) {
    return Card(
      margin: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(children: [
              Expanded(child: Text(title, style: Theme.of(context).textTheme.titleMedium?.copyWith(fontWeight: FontWeight.bold))),
              if (trailing != null) trailing,
            ]),
            const SizedBox(height: 8),
            ...children,
          ],
        ),
      ),
    );
  }

  Widget _row(String label, String value, {Color? color}) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 3),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(width: 104, child: Text(label, style: const TextStyle(color: Colors.grey))),
          Expanded(child: Text(value, style: TextStyle(color: color, fontWeight: FontWeight.w500))),
        ],
      ),
    );
  }

  Widget _permRow(String label, bool ok, VoidCallback? onPressed, {String? btnText}) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: Row(children: [
        Icon(ok ? Icons.check_circle : Icons.cancel, color: ok ? Colors.green : Colors.red, size: 20),
        const SizedBox(width: 8),
        Expanded(child: Text(label)),
        if (onPressed != null) TextButton(onPressed: _busy ? null : onPressed, child: Text(btnText ?? '去授权')),
      ]),
    );
  }

  // ---------------- pages ----------------
  Widget _statusPage() {
    final running = _status['running'] == true || _perms['running'] == true;
    final wsConnected = _status['ws_connected'] == true;
    final paused = _status['paused'] == true || _cfg['paused'] == true;
    final sharingScreen = _status['sharing'] == true;
    final remain = (_status['share_remaining_sec'] is num) ? (_status['share_remaining_sec'] as num).toInt() : 0;
    final lastError = (_status['last_error'] ?? '').toString();
    final pausedRemain = (_status['pause_remaining_sec'] is num) ? (_status['pause_remaining_sec'] as num).toInt() : 0;
    final locationOnly = _status['location_only'] == true;
    final mediaTitle = (_status['media_title'] ?? '').toString();
    final mediaArtist = (_status['media_artist'] ?? '').toString();
    final scheduleEnabled = _status['schedule_enabled'] == true;
    final startMin = (_status['schedule_start_min'] is num) ? (_status['schedule_start_min'] as num).toInt() : 420;
    final endMin = (_status['schedule_end_min'] is num) ? (_status['schedule_end_min'] as num).toInt() : 1380;
    String fmt(int m) => '${(m ~/ 60).toString().padLeft(2, '0')}:${(m % 60).toString().padLeft(2, '0')}';
    final deviceName = (_cfg['device_name'] ?? '').toString();

    return ListView(
      padding: const EdgeInsets.only(top: 6, bottom: 24),
      children: [
        _section('共享状态', [
          Container(
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: paused ? Colors.orange.withValues(alpha: 0.12) : Colors.green.withValues(alpha: 0.12),
              borderRadius: BorderRadius.circular(12),
            ),
            child: Row(children: [
              Icon(paused ? Icons.pause_circle_filled : Icons.shield_outlined, color: paused ? Colors.orange : Colors.green, size: 32),
              const SizedBox(width: 10),
              Expanded(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Text(paused ? '已暂停共享' : '正在共享', style: TextStyle(fontWeight: FontWeight.bold, fontSize: 17, color: paused ? Colors.orange[800] : Colors.green[800])),
                Text(paused
                    ? (pausedRemain < 0 ? '手动暂停全部共享（重启后保持）' : '临时暂停，剩余 ${pausedRemain ~/ 60} 分 ${pausedRemain % 60} 秒')
                    : '正在上报位置${locationOnly ? '' : '、应用与媒体'}；可随时暂停'),
              ])),
            ]),
          ),
          const SizedBox(height: 10),
          Row(children: [
            Expanded(
              child: FilledButton.icon(
                onPressed: _busy ? null : () => _setPaused(paused ? 'resume' : 'pause', 0),
                icon: Icon(paused ? Icons.play_arrow : Icons.pause),
                label: Text(paused ? '恢复共享' : '暂停全部共享'),
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: OutlinedButton.icon(
                onPressed: _busy || paused ? null : () => _setPaused('pause', 15),
                icon: const Icon(Icons.timer),
                label: const Text('临时暂停 15 分钟'),
              ),
            ),
          ]),
          const SizedBox(height: 6),
          Row(children: [
            Expanded(
              child: OutlinedButton.icon(
                onPressed: _busy || paused ? null : () => _setPaused('pause', 60),
                icon: const Icon(Icons.timelapse),
                label: const Text('临时暂停 1 小时'),
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: OutlinedButton.icon(
                onPressed: _showScheduleDialog,
                icon: const Icon(Icons.schedule),
                label: Text(scheduleEnabled ? '时段 ${fmt(startMin)}–${fmt(endMin)}' : '设置共享时段'),
              ),
            ),
          ]),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            title: const Text('仅位置模式'),
            subtitle: const Text('只上传位置，不上传应用使用与正在播放'),
            value: locationOnly,
            onChanged: _busy ? null : (v) => _savePrivacy({'location_only': v}),
          ),
          const Divider(),
          _row('监测服务', running ? '运行中' : '已停止', color: running ? Colors.green : Colors.grey),
          _row('服务器连接', wsConnected ? '已连接' : '未连接', color: wsConnected ? Colors.green : Colors.orange),
          _row('服务已暂停', paused ? '是' : '否', color: paused ? Colors.orange : Colors.green),
          _row('画面共享', sharingScreen ? '共享中，剩余 ${remain ~/ 60} 分 ${remain % 60} 秒' : '未开启', color: sharingScreen ? Colors.green : Colors.grey),
          _row('最近同步', _fmtTs(_status['last_sync_ts'] ?? _status['last_heartbeat_ts'])),
          _row('最近定位', _fmtTs(_status['last_location_ts'])),
          _row('当前应用', '${_status['last_usage_app'] ?? ''}${(_status['last_usage_pkg'] ?? '') != '' ? ' (${_status['last_usage_pkg']})' : ''}'),
          _row('正在听', mediaTitle.isEmpty ? (locationOnly || paused ? '已暂停上报' : '暂无媒体信息') : '$mediaTitle${mediaArtist.isNotEmpty ? ' — $mediaArtist' : ''}'),
          _row('待补传（数据）', '${_status['outbox'] ?? 0} 条'),
          _row('待上传（图片）', '${_shareQueue.length + ((_status['share_queue'] is num) ? (_status['share_queue'] as num).toInt() : 0)} 张'),
          if (lastError.isNotEmpty) _row('错误', lastError, color: Colors.red),
          const SizedBox(height: 8),
          TextField(
            controller: _manualCtrl,
            maxLength: 80,
            decoration: const InputDecoration(labelText: '手动状态（公开显示「正在做」，如：写代码 / 复习）', border: OutlineInputBorder()),
          ),
          Align(
            alignment: Alignment.centerRight,
            child: FilledButton.tonal(
              onPressed: _busy ? null : () => _savePrivacy({'manual_status': _manualCtrl.text.trim()}),
              child: const Text('保存手动状态'),
            ),
          ),
        ]),
        _section('服务控制', [
          Row(children: [
            Expanded(
              child: FilledButton.icon(
                onPressed: _busy ? null : () => _run(() async {
                  if (running) {
                    await _invoke('stopMonitor');
                  } else {
                    final r = await _invoke('startMonitor');
                    if (r != null) _snack('已启动监测服务');
                  }
                }),
                icon: Icon(running ? Icons.stop : Icons.play_arrow),
                label: Text(running ? '停止监测' : '启动监测'),
              ),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: OutlinedButton.icon(
                onPressed: _busy ? null : () => _run(() async {
                  if (sharingScreen) {
                    await _invoke('stopScreenShare');
                  } else {
                    if (!running) { _snack('请先启动监测服务'); return; }
                    await _invoke('startScreenShare');
                  }
                }),
                icon: Icon(sharingScreen ? Icons.screen_share : Icons.screenshot_monitor),
                label: Text(sharingScreen ? '停止共享' : '开启画面共享'),
              ),
            ),
          ]),
          const SizedBox(height: 6),
          const Text('画面共享需在系统弹窗中点“开始录制”，超时自动关闭；暂停共享时会自动停止画面共享。收到截图/定位请求都会弹出通知，需要你手动点“同意”。', style: TextStyle(fontSize: 12, color: Colors.grey)),
        ]),
        _section('一键配对与服务器', [
          if (deviceName.isNotEmpty) _row('当前设备', deviceName),
          Row(children: [
            Expanded(
              child: FilledButton.icon(
                onPressed: _busy ? null : _scanPair,
                icon: const Icon(Icons.qr_code_scanner),
                label: const Text('扫码配对'),
              ),
            ),
            const SizedBox(width: 10),
            Expanded(
              child: OutlinedButton.icon(
                onPressed: _busy ? null : _showManualPairDialog,
                icon: const Icon(Icons.keyboard),
                label: const Text('手动输入配对码'),
              ),
            ),
          ]),
          const SizedBox(height: 8),
          const Text('在网页控制台「设备」页生成配对二维码，App 扫码后自动获得 API 地址、设备令牌和设备名称，无需手填。', style: TextStyle(fontSize: 12, color: Colors.grey)),
          const Divider(),
          TextField(controller: _nameCtrl, decoration: const InputDecoration(labelText: '设备名称', border: OutlineInputBorder()), maxLength: 64),
          const SizedBox(height: 6),
          TextField(controller: _urlCtrl, decoration: const InputDecoration(labelText: '服务器地址', hintText: 'https://api.example.com', border: OutlineInputBorder()), keyboardType: TextInputType.url),
          const SizedBox(height: 10),
          TextField(controller: _tokenCtrl, decoration: const InputDecoration(labelText: '设备令牌', border: OutlineInputBorder()), obscureText: true),
          const SizedBox(height: 10),
          FilledButton.icon(
            onPressed: _busy ? null : () => _run(_saveConfig),
            icon: const Icon(Icons.save),
            label: const Text('保存手动配置'),
          ),
        ]),
      ],
    );
  }

  String _notifTypeLabel(String t) {
    const m = {'message': '留言', 'question': '提问', 'like': '点赞', 'comment': '评论', 'device': '设备', 'system': '系统'};
    return m[t] ?? '通知';
  }

  Widget _notificationsPage() {
    final source = _notifComments?['source']?.toString() ?? 'none';
    return RefreshIndicator(
      onRefresh: _loadNotifications,
      child: ListView(
        padding: const EdgeInsets.only(top: 6, bottom: 24),
        children: [
          Card(
            margin: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
            child: Padding(
              padding: const EdgeInsets.all(14),
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Row(children: [
                  Expanded(child: Text('通知中心', style: Theme.of(context).textTheme.titleMedium?.copyWith(fontWeight: FontWeight.bold))),
                  if (_unread > 0) Chip(label: Text('未读 $_unread'), visualDensity: VisualDensity.compact),
                  TextButton(onPressed: () => _loadNotifications(), child: const Text('刷新')),
                  TextButton(onPressed: _unread == 0 ? null : () => _markRead(const [], all: true), child: const Text('全部已读')),
                ]),
                if (source == 'none') const Padding(
                  padding: EdgeInsets.only(top: 4),
                  child: Text('评论通知尚未接入（留言、提问、点赞、设备事件已接入）。可在服务器配置 Giscus Webhook 或 GitHub Token 轮询。', style: TextStyle(fontSize: 12, color: Colors.orange)),
                ),
              ]),
            ),
          ),
          if (_notifs.isEmpty)
            const Padding(padding: EdgeInsets.all(24), child: Center(child: Text('暂无通知', style: TextStyle(color: Colors.grey))))
          else
            ..._notifs.map((raw) {
              final n = raw is Map ? Map<String, dynamic>.from(raw) : <String, dynamic>{};
              final unread = n['read'] != true;
              final link = (n['link'] ?? '').toString();
              return Card(
                margin: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
                child: ListTile(
                  leading: CircleAvatar(
                    backgroundColor: unread ? Theme.of(context).colorScheme.primaryContainer : Colors.grey.shade200,
                    child: Text(_notifTypeLabel((n['type'] ?? '').toString()), style: const TextStyle(fontSize: 11)),
                  ),
                  title: Text('${n['title'] ?? ''}${(n['count'] is num && (n['count'] as num) > 1) ? ' ×${n['count']}' : ''}', style: TextStyle(fontWeight: unread ? FontWeight.bold : FontWeight.normal)),
                  subtitle: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                    if ((n['body'] ?? '').toString().isNotEmpty) Text((n['body'] ?? '').toString()),
                    Text(_fmtTs(n['updated_at'] ?? n['created_at']), style: const TextStyle(fontSize: 11, color: Colors.grey)),
                  ]),
                  trailing: unread ? const Icon(Icons.mark_email_unread, size: 18, color: Colors.blue) : const Icon(Icons.done, size: 18, color: Colors.grey),
                  onTap: () async {
                    final id = (n['id'] is num) ? (n['id'] as num).toInt() : 0;
                    if (unread && id > 0) {
                      await _api('POST', '/api/v1/owner/notifications/read', {'ids': [id]});
                      await _loadNotifications();
                    }
                    if (link.isNotEmpty) {
                      String url = link;
                      if (link.startsWith('/')) {
                        final base = _urlCtrl.text.trim().replaceFirst(RegExp(r'//api\.'), '//').replaceFirst(RegExp(r'//api:'), '//');
                        url = base + link;
                      }
                      await _invoke('openUrl', {'url': url});
                    }
                  },
                ),
              );
            }),
        ],
      ),
    );
  }

  Widget _draftsPage() {
    final drafts = List<dynamic>.from(_drafts)..sort((a, b) {
      final ta = (a is Map && a['updated_at'] is num) ? (a['updated_at'] as num) : 0;
      final tb = (b is Map && b['updated_at'] is num) ? (b['updated_at'] as num) : 0;
      return tb.compareTo(ta);
    });
    return RefreshIndicator(
      onRefresh: _loadDrafts,
      child: ListView(
        padding: const EdgeInsets.only(top: 6, bottom: 24),
        children: [
          Card(
            margin: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
            child: Padding(
              padding: const EdgeInsets.all(14),
              child: Row(children: [
                Expanded(child: Text('草稿箱（文章草稿）', style: Theme.of(context).textTheme.titleMedium?.copyWith(fontWeight: FontWeight.bold))),
                TextButton(onPressed: _loadDrafts, child: const Text('刷新')),
                FilledButton.icon(
                  onPressed: () => _openDraftEditor(null),
                  icon: const Icon(Icons.edit, size: 18),
                  label: const Text('快速记录'),
                ),
              ]),
            ),
          ),
          const Padding(
            padding: EdgeInsets.symmetric(horizontal: 16),
            child: Text('文本分享和快速记录都会保存为文章草稿，不会发布为短动态。发布请在网页控制台「草稿箱」中操作。', style: TextStyle(fontSize: 12, color: Colors.grey)),
          ),
          if (_draftQueue.isNotEmpty) ...[
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 12, 16, 4),
              child: Row(children: [
                Expanded(child: Text('本地待同步草稿（${_draftQueue.length}）', style: const TextStyle(fontWeight: FontWeight.bold))),
                TextButton(onPressed: () => _flushDraftQueue(), child: const Text('重试同步')),
              ]),
            ),
            ..._draftQueue.map((raw) {
              final m = raw is Map ? Map<String, dynamic>.from(raw) : <String, dynamic>{};
              return Card(
                margin: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
                child: ListTile(
                  leading: const Icon(Icons.cloud_off, color: Colors.orange),
                  title: Text((m['title'] ?? '').toString().isEmpty ? '未命名草稿' : (m['title'] ?? '').toString()),
                  subtitle: Text('${(m['content'] ?? '').toString()}\n${m['error'] ?? '等待网络恢复'}', maxLines: 3, overflow: TextOverflow.ellipsis),
                  trailing: IconButton(icon: const Icon(Icons.delete_outline), onPressed: () async {
                    await _invoke('removeDraftQueue', {'uid': (m['uid'] ?? '').toString()});
                    _loadQueues();
                  }),
                  onTap: () => _openDraftEditor(null, prefillContent: (m['content'] ?? '').toString()),
                ),
              );
            }),
          ],
          if (drafts.isEmpty && _draftQueue.isEmpty)
            const Padding(padding: EdgeInsets.all(24), child: Center(child: Text('还没有草稿，点击「快速记录」写一条吧', style: TextStyle(color: Colors.grey))))
          else
            ...drafts.map((raw) {
              final d = raw is Map ? Map<String, dynamic>.from(raw) : <String, dynamic>{};
              final source = (d['source'] ?? 'console').toString();
              return Card(
                margin: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
                child: ListTile(
                  leading: Icon(source == 'console' ? Icons.desktop_windows : Icons.phone_android, color: Colors.blueGrey),
                  title: Text((d['title'] ?? '未命名草稿').toString(), style: const TextStyle(fontWeight: FontWeight.w600)),
                  subtitle: Text('${source == 'console' ? '来源：控制台' : '来源：手机'} · ${_fmtTs(d['updated_at'] ?? d['created_at'])}\n${(d['content'] ?? '').toString()}', maxLines: 3, overflow: TextOverflow.ellipsis),
                  trailing: Row(mainAxisSize: MainAxisSize.min, children: [
                    IconButton(icon: const Icon(Icons.edit_outlined), onPressed: () => _openDraftEditor(d)),
                    IconButton(icon: const Icon(Icons.delete_outline), onPressed: () {
                      final id = (d['id'] is num) ? (d['id'] as num).toInt() : int.tryParse('${d['id']}') ?? 0;
                      if (id > 0) _deleteDraft(id);
                    }),
                  ]),
                  onTap: () => _openDraftEditor(d),
                ),
              );
            }),
        ],
      ),
    );
  }

  Widget _settingsPage() {
    final shareQueueCount = _shareQueue.length;
    return ListView(
      padding: const EdgeInsets.only(top: 6, bottom: 24),
      children: [
        _section('隐私', [
          TextField(
            controller: _ignoreCtrl,
            decoration: const InputDecoration(labelText: '隐藏的应用包名（每行一个，可选）', hintText: 'com.example.bank\ncom.example.password', border: OutlineInputBorder()),
            maxLines: 3,
          ),
          const SizedBox(height: 6),
          const Text('被隐藏的应用在控制台/网站显示为「已隐藏」；如当前正在播放的媒体来自隐藏应用，歌曲信息也会隐藏。', style: TextStyle(fontSize: 12, color: Colors.grey)),
          const SizedBox(height: 8),
          Row(children: [
            Expanded(child: FilledButton.tonal(onPressed: _busy ? null : () => _run(_saveConfig), child: const Text('保存隐藏应用列表'))),
            const SizedBox(width: 8),
            Expanded(child: OutlinedButton(onPressed: _showScheduleDialog, child: const Text('共享时段'))),
          ]),
        ]),
        _section('所需权限', [
          _permRow('定位（精确/粗略）', _perms['fine_location'] == true, () => _invoke('requestBasicPermissions')),
          _permRow('后台定位（始终允许）', _perms['background_location'] == true, () => _invoke('requestBackgroundLocation')),
          _permRow('通知', _perms['notifications'] == true, () => _invoke('requestNotificationPermission')),
          _permRow('使用情况访问（当前应用 / 屏幕时间）', _perms['usage_access'] == true, () => _invoke('openUsageAccess')),
          _permRow('通知使用权（正在播放的媒体）', _perms['notification_listener'] == true, () => _invoke('openNotificationListenerSettings')),
          _permRow('身体活动（可选，步数）', _perms['activity_recognition'] == true, () => _invoke('requestActivityRecognition')),
          _permRow('相机（可选，仅扫码配对）', _perms['camera'] == true, () => _invoke('requestCameraPermission')),
          _permRow('忽略电池优化', _perms['battery_ignored'] == true, () => _invoke('requestIgnoreBattery')),
          const SizedBox(height: 4),
          OutlinedButton.icon(
            onPressed: _busy ? null : () => _invoke('openAppDetails'),
            icon: const Icon(Icons.settings_applications),
            label: const Text('应用详情（自启动 / 后台运行）'),
          ),
          const SizedBox(height: 4),
          const Text('OriginOS 还需在系统设置中允许自启动、后台高耗电，并在多任务里锁定本应用；通知使用权在「设置 → 通知与状态栏 → 通知使用权」中开启。', style: TextStyle(fontSize: 12, color: Colors.grey)),
        ]),
        _section('地点与出行（Geofence）', [
          Row(children: [
            const Expanded(child: Text('到达/离开设定地点时记录事件，公开页仍只显示城市级位置。', style: TextStyle(fontSize: 12, color: Colors.grey))),
            TextButton.icon(onPressed: () => _showGeofenceDialog(), icon: const Icon(Icons.add_location_alt, size: 18), label: const Text('添加')),
          ]),
          if (_geos.isEmpty) const Padding(padding: EdgeInsets.symmetric(vertical: 6), child: Text('还没有设置地点', style: TextStyle(color: Colors.grey))),
          ..._geos.map((raw) {
            final g = raw is Map ? Map<String, dynamic>.from(raw) : <String, dynamic>{};
            return ListTile(
              contentPadding: EdgeInsets.zero,
              leading: const Icon(Icons.place_outlined),
              title: Text('${g['name'] ?? ''}${g['public_label'] == true ? '（公开标签）' : ''}'),
              subtitle: Text('${g['lat']}, ${g['lon']} · 半径 ${g['radius_m']} 米'),
              trailing: Row(mainAxisSize: MainAxisSize.min, children: [
                IconButton(icon: const Icon(Icons.edit_outlined), onPressed: () => _showGeofenceDialog(g)),
                IconButton(icon: const Icon(Icons.delete_outline), onPressed: () async {
                  final res = await _api('DELETE', '/api/v1/owner/geofences/${g['id']}');
                  if (res['ok'] == true) _loadGeofences(); else _snack((res['error'] ?? '删除失败').toString());
                }),
              ]),
            );
          }),
        ]),
        _section('待上传图片队列', [
          if (_shareQueue.isEmpty) const Text('没有待上传的图片', style: TextStyle(color: Colors.grey)),
          ..._shareQueue.map((raw) {
            final q = raw is Map ? Map<String, dynamic>.from(raw) : <String, dynamic>{};
            return ListTile(
              contentPadding: EdgeInsets.zero,
              leading: const Icon(Icons.image_outlined),
              title: Text((q['title'] ?? '').toString().isEmpty ? '未命名图片' : (q['title'] ?? '').toString()),
              subtitle: Text('${q['album'] ?? ''} · ${q['error'] ?? '等待重试'}'),
              trailing: IconButton(icon: const Icon(Icons.delete_outline), onPressed: () async {
                await _invoke('deletePendingShare', {'id': (q['id'] ?? '').toString()});
                await _loadQueues();
              }),
            );
          }),
          if (shareQueueCount > 0) Align(
            alignment: Alignment.centerRight,
            child: FilledButton.tonalIcon(
              onPressed: _busy ? null : () async {
                await _invoke('retryShareQueue');
                await _loadQueues();
                _snack('已尝试补传，剩余 $shareQueueCount 张');
              },
              icon: const Icon(Icons.cloud_upload_outlined),
              label: const Text('全部重试上传'),
            ),
          ),
        ]),
        _section('网站摘要', [
          _row('近 7 天访问', '${_dashboard['visits_7d'] ?? 0}'),
          _row('累计点赞', '${_dashboard['total_likes'] ?? 0}'),
          _row('待审核留言', '${_dashboard['pending_messages'] ?? 0}'),
          _row('文章草稿', '${_dashboard['drafts'] ?? 0}'),
          _row('未读通知', '${_dashboard['unread_notifications'] ?? _unread}'),
          const Text('桌面小组件会定期刷新这些摘要；点击小组件「快速记录」可直接写草稿。', style: TextStyle(fontSize: 12, color: Colors.grey)),
        ]),
      ],
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('设备监测'),
        centerTitle: true,
        actions: [
          if (_unread > 0)
            Padding(
              padding: const EdgeInsets.only(right: 8),
              child: Badge(label: Text('$_unread'), child: const Icon(Icons.notifications_outlined)),
            ),
        ],
      ),
      body: IndexedStack(
        index: _tab,
        children: [
          _statusPage(),
          _notificationsPage(),
          _draftsPage(),
          _settingsPage(),
        ],
      ),
      bottomNavigationBar: NavigationBar(
        selectedIndex: _tab,
        onDestinationSelected: (i) {
          setState(() => _tab = i);
          if (i == 1) _loadNotifications();
          if (i == 2) { _loadDrafts(); _loadQueues(); }
          if (i == 3) { _loadGeofences(); _loadQueues(); }
        },
        destinations: const [
          NavigationDestination(icon: Icon(Icons.dashboard_outlined), selectedIcon: Icon(Icons.dashboard), label: '状态'),
          NavigationDestination(icon: Icon(Icons.notifications_outlined), selectedIcon: Icon(Icons.notifications), label: '通知'),
          NavigationDestination(icon: Icon(Icons.edit_note_outlined), selectedIcon: Icon(Icons.edit_note), label: '草稿'),
          NavigationDestination(icon: Icon(Icons.tune_outlined), selectedIcon: Icon(Icons.tune), label: '设置'),
        ],
      ),
    );
  }
}
