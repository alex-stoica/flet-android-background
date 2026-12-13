import 'dart:convert';
import 'dart:io';
import 'dart:isolate';
import 'dart:ui';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:serious_python/serious_python.dart';

int workerHandle() => PluginUtilities.getCallbackHandle(pythonWorkMain)!.toRawHandle();

@pragma('vm:entry-point')
Future<void> pythonWorkMain() async {
  WidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('flet_android_background/worker');
  var outcome = 'retry';
  File? result;
  try {
    final job = (await channel.invokeMapMethod<String, dynamic>('job'))!;
    final runtime = jsonDecode(job.remove('runtime') as String) as Map;
    result = File(job.remove('result') as String);
    if (job.remove('refresh') == true) {
      final app = await SeriousPython.prepareApp();
      final name = (runtime['entry'] as String).split('/').last;
      runtime['entry'] = '$app/$name';
    }
    Directory.current = runtime['cwd'] as String;
    final bridge = job.remove('bridge') as int;
    final socket = '${result.parent.path}/flet-notify-$pid';
    var ready = false;
    if (bridge != 0) {
      try {
        final start = PluginUtilities.getCallbackFromHandle(CallbackHandle.fromRawHandle(bridge));
        if (start != null) {
          await start(socket);
          ready = true;
        }
      } catch (error) {
        debugPrint('Notification bridge failed: $error');
      }
    }
    final environment = <String, String>{
      ...Map<String, String>.from(runtime['environment'] as Map),
      if (ready) 'FLET_NOTIFICATION_SOCKET': socket,
      'FLET_PYTHON_WORK': jsonEncode(job),
      'FLET_PYTHON_WORK_RESULT': result.path,
    };
    await _runPython(runtime['entry'] as String, environment, RootIsolateToken.instance!);
    if (!await result.exists()) throw StateError('Python exited without a result');
    outcome = await result.readAsString();
  } catch (error, stack) {
    debugPrint('Python work failed: $error\n$stack');
  } finally {
    if (result != null) {
      final socket = File('${result.parent.path}/flet-notify-$pid');
      if (await FileSystemEntity.type(socket.path) != FileSystemEntityType.notFound) {
        try {
          await socket.delete();
        } on FileSystemException catch (error) {
          debugPrint('Worker socket cleanup failed: $error');
        }
      }
      if (await result.exists()) await result.delete();
    }
    await channel.invokeMethod('finished', outcome);
  }
}

Future<void> _runPython(String path, Map<String, String> env, RootIsolateToken token) =>
    Isolate.run(() async {
      BackgroundIsolateBinaryMessenger.ensureInitialized(token);
      DartPluginRegistrant.ensureInitialized();
      final error = await SeriousPython.runProgram(
        path,
        environmentVariables: env,
        script: 'from flet_android_background.jobs import run_worker\nrun_worker()',
        sync: true,
      );
      if (error != null) throw StateError(error);
    });
