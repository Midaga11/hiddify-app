import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flutter/services.dart';
import 'package:hooks_riverpod/hooks_riverpod.dart';
import 'package:hiddify/features/profile/data/profile_data_providers.dart';
import 'package:material_ui/material_ui.dart';
import 'package:uuid/uuid.dart';
import 'package:hiddify/utils/utils.dart';

const _zeusApiBaseUrl = String.fromEnvironment(
  'ZEUS_API_BASE_URL',
  defaultValue: 'https://y6.sahoria.ir',
);
const _zeusStorage = MethodChannel('com.zeus.app/secure_storage');

class _ZeusVault {
  Future<String?> read() async => await _zeusStorage.invokeMethod<String>('read');

  Future<void> write(String value) async {
    await _zeusStorage.invokeMethod<void>('write', {'value': value});
  }

  Future<void> clear() async => _zeusStorage.invokeMethod<void>('clear');
}

class _ZeusSession {
  const _ZeusSession({required this.deviceId, required this.token});
  final String deviceId;
  final String token;

  Map<String, dynamic> toJson() => {'device_id': deviceId, 'access_token': token};

  static _ZeusSession? parse(String? raw) {
    if (raw == null || raw.isEmpty) return null;
    try {
      final value = jsonDecode(raw) as Map<String, dynamic>;
      final device = value['device_id'] as String?;
      final token = value['access_token'] as String?;
      if (device == null || device.length < 16 || token == null || token.isEmpty) return null;
      return _ZeusSession(deviceId: device, token: token);
    } catch (_) {
      return null;
    }
  }
}

class ZeusGate extends ConsumerStatefulWidget {
  const ZeusGate({required this.child, super.key});
  final Widget child;

  @override
  ConsumerState<ZeusGate> createState() => _ZeusGateState();
}

class _ZeusGateState extends ConsumerState<ZeusGate> with WidgetsBindingObserver {
  final _vault = _ZeusVault();
  final _dio = Dio(BaseOptions(
    baseUrl: _zeusApiBaseUrl,
    connectTimeout: const Duration(seconds: 15),
    receiveTimeout: const Duration(seconds: 30),
    sendTimeout: const Duration(seconds: 15),
    headers: {'Accept': 'application/json', 'Content-Type': 'application/json'},
  ));

  _ZeusSession? _session;
  bool _loading = true;
  bool _busy = false;
  String? _error;
  String _code = '';
  bool _refreshing = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    if (!PlatformUtils.isAndroid) {
      _loading = false;
      return;
    }
    _restore();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _dio.close(force: true);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && _session != null) {
      _refreshServices();
    }
  }

  Future<String> _deviceId() async {
    final stored = _ZeusSession.parse(await _vault.read());
    if (stored != null) return stored.deviceId;
    // Keep the installation ID even before login, so reinstall/device-reset handling is predictable.
    final raw = await _vault.read();
    if (raw != null) {
      try {
        final map = jsonDecode(raw) as Map<String, dynamic>;
        final existing = map['device_id'] as String?;
        if (existing != null && existing.length >= 16) return existing;
      } catch (_) {}
    }
    return const Uuid().v4();
  }

  Future<void> _restore() async {
    try {
      final raw = await _vault.read();
      final session = _ZeusSession.parse(raw);
      if (!mounted) return;
      setState(() {
        _session = session;
        _loading = false;
      });
      if (session != null) _refreshServices();
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _error = 'ذخیره‌سازی امن دستگاه در دسترس نیست: ${e.message ?? e.code}';
      });
    }
  }

  Future<void> _activate() async {
    final code = _code.trim().toUpperCase();
    if (code.isEmpty || _busy) return;
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      final deviceId = await _deviceId();
      final response = await _dio.post<Map<String, dynamic>>(
        '/api/zeus.php',
        data: {'action': 'redeem', 'activation_code': code, 'device_id': deviceId},
      );
      final body = response.data ?? const <String, dynamic>{};
      final data = body['data'] as Map<String, dynamic>? ?? const {};
      final token = data['access_token'] as String?;
      if (body['status'] != true || token == null || token.isEmpty) {
        throw StateError((body['message'] as String?) ?? 'کد فعال‌سازی پذیرفته نشد.');
      }
      final session = _ZeusSession(deviceId: deviceId, token: token);
      await _vault.write(jsonEncode(session.toJson()));
      if (!mounted) return;
      setState(() {
        _session = session;
        _busy = false;
        _code = '';
      });
      await _refreshServices();
    } on DioException catch (e) {
      final data = e.response?.data;
      final message = data is Map ? data['message']?.toString() : null;
      if (mounted) setState(() {
        _busy = false;
        _error = message ?? 'ارتباط با سرور برقرار نشد. اینترنت و آدرس API را بررسی کنید.';
      });
    } catch (e) {
      if (mounted) setState(() {
        _busy = false;
        _error = e.toString().replaceFirst('Bad state: ', '');
      });
    }
  }

  Future<void> _refreshServices() async {
    final session = _session;
    if (session == null || _refreshing) return;
    _refreshing = true;
    try {
      final response = await _dio.get<Map<String, dynamic>>(
        '/api/zeus.php',
        queryParameters: {'action': 'servers'},
        options: Options(headers: {
          'Authorization': 'Bearer ${session.token}',
          'X-ZEUS-Device': session.deviceId,
        }),
      );
      final body = response.data ?? const <String, dynamic>{};
      if (body['status'] != true) throw StateError((body['message'] as String?) ?? 'دریافت سرویس‌ها ناموفق بود.');
      final data = body['data'] as Map<String, dynamic>? ?? const {};
      final servers = (data['servers'] as List<dynamic>? ?? const [])
          .whereType<Map>()
          .map((item) => Map<String, dynamic>.from(item))
          .where((item) => (item['subscription_url'] as String? ?? '').trim().isNotEmpty)
          .toList();

      final profiles = await ref.read(profileRepositoryProvider.future);
      final active = await profiles.getActiveProfile().run();
      final alreadyHasActive = active.fold((_) => false, (profile) => profile != null);
      for (var i = 0; i < servers.length; i++) {
        final item = servers[i];
        final url = (item['subscription_url'] as String).trim();
        final result = await profiles.upsertRemote(
          url,
          activate: !alreadyHasActive && i == 0,
        ).run();
        result.match(
          (failure) => throw StateError('ذخیره پروفایل ${item['name'] ?? ''} ناموفق بود: $failure'),
          (_) {},
        );
      }
      if (mounted) setState(() => _error = null);
    } on DioException catch (e) {
      if (e.response?.statusCode == 401) {
        // Preserve the installation ID: the server permanently binds the account to this device.
        await _vault.write(jsonEncode({'device_id': session.deviceId}));
        if (mounted) setState(() {
          _session = null;
          _error = 'نشست منقضی یا نامعتبر است. کد فعال‌سازی جدید وارد کنید.';
        });
      } else if (mounted) {
        setState(() => _error = 'به‌روزرسانی سرویس‌ها انجام نشد؛ اتصال اینترنت را بررسی کنید.');
      }
    } catch (e) {
      if (mounted) setState(() => _error = 'خطا در همگام‌سازی سرویس‌ها: $e');
    } finally {
      _refreshing = false;
    }
  }

  @override
  Widget build(BuildContext context) {
    if (!PlatformUtils.isAndroid) return widget.child;
    if (_loading) {
      return const Scaffold(
        backgroundColor: Color(0xFF090909),
        body: Center(child: CircularProgressIndicator(color: Color(0xFFD6AE55))),
      );
    }
    if (_session != null) return widget.child;
    return Scaffold(
      backgroundColor: const Color(0xFF090909),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 420),
            child: Padding(
              padding: const EdgeInsets.all(28),
              child: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  const Icon(Icons.bolt_rounded, color: Color(0xFFD6AE55), size: 64),
                  const SizedBox(height: 18),
                  const Text('ZEUS VPN', textAlign: TextAlign.center,
                    style: TextStyle(color: Color(0xFFD6AE55), fontSize: 28, fontWeight: FontWeight.w800, letterSpacing: 2)),
                  const SizedBox(height: 10),
                  const Text('برای ورود، کد فعال‌سازی ارسال‌شده توسط ربات میرزا را وارد کنید.',
                    textAlign: TextAlign.center, style: TextStyle(color: Colors.white70, height: 1.6)),
                  const SizedBox(height: 28),
                  TextField(
                    onChanged: (value) => _code = value,
                    textCapitalization: TextCapitalization.characters,
                    autocorrect: false,
                    enableSuggestions: false,
                    textAlign: TextAlign.center,
                    style: const TextStyle(color: Colors.white, letterSpacing: 2, fontSize: 18),
                    decoration: InputDecoration(
                      hintText: 'کد فعال‌سازی',
                      hintStyle: const TextStyle(color: Colors.white38),
                      filled: true,
                      fillColor: const Color(0xFF171717),
                      border: OutlineInputBorder(borderRadius: BorderRadius.circular(14), borderSide: BorderSide.none),
                    ),
                  ),
                  const SizedBox(height: 16),
                  FilledButton(
                    onPressed: _busy ? null : _activate,
                    style: FilledButton.styleFrom(
                      backgroundColor: const Color(0xFFD6AE55),
                      foregroundColor: const Color(0xFF111111),
                      padding: const EdgeInsets.symmetric(vertical: 16),
                    ),
                    child: _busy
                        ? const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2, color: Color(0xFF111111)))
                        : const Text('فعال‌سازی و ورود', style: TextStyle(fontWeight: FontWeight.bold)),
                  ),
                  if (_error != null) ...[
                    const SizedBox(height: 18),
                    Text(_error!, textAlign: TextAlign.center, style: const TextStyle(color: Color(0xFFFF8A80))),
                  ],
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
