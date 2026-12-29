// Read-only SDK boundary. Kotlin owns all declaration, expression and binary
// emission. This optional verifier is not required to build an application.
import 'dart:convert';
import 'dart:io';

import 'package:kernel/kernel.dart';
import 'package:kernel/binary/tag.dart' show expectedSdkHash;
import 'package:kernel/target/targets.dart';
import 'package:kernel/verifier.dart';

part 'audit.dart';

Future<void> main(List<String> args) async {
  try {
    if (args.length != 3 || args[1].substring(0, 10) != expectedSdkHash) {
      throw ArgumentError('Expected command, SDK revision and Kernel component');
    }
    final component = loadComponentFromBinary(args[2]);
    switch (args.first) {
      case 'inspect':
        stdout.writeln(jsonEncode(inspectBinary(component)));
      case 'audit-aot':
        File('aot-report.json').writeAsStringSync(jsonEncode(auditAot(component)));
      default:
        throw ArgumentError('Unknown Kernel command');
    }
  } catch (e, stack) {
    stderr.writeln('kDart Kernel: $e');
    if (Platform.environment['KDART_DEBUG'] == '1') stderr.writeln(stack);
    exitCode = 2;
  }
}
