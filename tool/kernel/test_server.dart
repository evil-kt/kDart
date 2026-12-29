import 'dart:convert';
import 'dart:io';

/// Flutter expects a long-lived frontend server. Import the already linked
/// application as a binary dependency. Never modify the compiler's response.
Future<void> main(List<String> args) async {
  final env = Platform.environment;
  final sdk = Directory(env['KDART_TEST_SDK']!);
  final server = File.fromUri(sdk.uri.resolve('bin/snapshots/frontend_server_aot.dart.snapshot'));
  final exe = File.fromUri(
    sdk.uri.resolve(Platform.isWindows ? 'bin/dartaotruntime.exe' : 'bin/dartaotruntime'),
  );
  // --import-dill and Flutter's optional initialization cache are exclusive.
  final flags = <String>[];
  for (int i = 0; i < args.length; i++) {
    if (args[i] == '--initialize-from-dill') {
      i++;
      continue;
    }
    if (!args[i].startsWith('--initialize-from-dill=')) flags.add(args[i]);
  }
  final child = await Process.start(exe.path, [
    server.path,
    ...flags,
    '--import-dill=${env["KDART_TEST_COMPONENT"]}',
  ]);
  final stderrDone = child.stderr.forEach(stderr.add);
  final input = stdin.listen(child.stdin.add, onDone: child.stdin.close);
  try {
    String? boundary;
    await for (final line in child.stdout.transform(utf8.decoder).transform(const LineSplitter())) {
      if (line.startsWith('result ')) boundary = line.substring('result '.length);
      if (boundary != null && line.startsWith('$boundary ') && line.endsWith(' 0')) {
        final path = line.substring(boundary.length + 1, line.length - 2);
        final result = File(path);
        if (!result.isAbsolute || !result.existsSync())
          throw StateError('Unexpected front-end response: $line');
        final inspection = await Process.run(env['KDART_TEST_COMPILER']!, [
          '--dill-test',
          path,
          env['KDART_TEST_REVISION']!,
          env['KDART_TEST_MODULE']!,
        ], runInShell: Platform.isWindows);
        if (inspection.exitCode != 0) {
          stderr.write(inspection.stderr);
          throw StateError('Kotlin could not read the Flutter test component');
        }
        final counts = jsonDecode(inspection.stdout as String) as Map<String, dynamic>;
        File(env['KDART_TEST_RECORD']!).writeAsStringSync('${jsonEncode(counts)}\n', mode: FileMode.append);
        boundary = null;
      }
      stdout.writeln(line);
    }
    final code = await child.exitCode;
    await stderrDone;
    if (code != 0) exit(code);
  } finally {
    await input.cancel();
    child.kill();
  }
}
