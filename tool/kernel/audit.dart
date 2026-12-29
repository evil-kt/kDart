part of 'main.dart';

final String? module = File("kmr.json").existsSync()
    ? jsonDecode(File("kmr.json").readAsStringSync())["name"] as String?
    : null;

bool kotlin(Uri uri) =>
    uri.scheme == 'org-dartlang-kdart' &&
    uri.path.endsWith('.kt') &&
    (module == null || uri.pathSegments.firstOrNull == module);

Iterable<Member> members(Library lib) sync* {
  yield* lib.members;
  for (final c in lib.classes) {
    yield* c.members;
  }
}

/// Count implementation slots, separately from default constructors, SDK mixin
/// copies, constant fields, abstract members and synthesized enum/JS helpers.
bool implementation(Member m) => switch (m) {
  Procedure p => !p.isAbstract && !p.isSynthetic,
  Field f => f.isStatic && !f.isConst,
  Constructor c => c.function.body is Block,
};

Map<String, int> countBodies(Component c) {
  final result = <String, int>{};
  for (final lib in c.libraries.where((l) => kotlin(l.fileUri))) {
    for (final m in members(lib)) {
      if (!kotlin(m.fileUri) || !implementation(m)) continue;
      final path = m.fileUri.pathSegments.last;
      result[path] = (result[path] ?? 0) + 1;
    }
  }
  return result;
}

Map<String, Object> inspectBinary(Component component) {
  final owned = component.libraries.where((l) => kotlin(l.fileUri)).toSet();
  final sources = <Uri, String>{};
  var classes = 0, constructors = 0;
  for (final lib in owned) {
    for (final cls in lib.classes) {
      classes++;
      if (!kotlin(cls.fileUri)) throw StateError('Foreign class ${cls.name} in Kotlin library');
      constructors += cls.constructors.length;
    }
    for (final m in members(lib)) {
      if (m is Procedure && !m.isAbstract && (m.isExternal || m.function.body == null)) {
        throw StateError('Unlinked procedure ${m.name} in ${m.fileUri}');
      }
      if (!kotlin(m.fileUri)) {
        // Copied SDK mixin methods retain the original SDK locations.
        if (m.enclosingClass?.isAnonymousMixin == true && m is! Constructor) continue;
        throw StateError('Non-Kotlin declaration ${m.name} in ${lib.importUri}');
      }
      final uri = m.fileUri;
      final expected = sources.putIfAbsent(uri, () {
        final path = uri.pathSegments.last;
        final text = File(path).readAsStringSync().replaceAll('\r\n', '\n');
        if (component.uriToSource[uri]?.text != text)
          throw StateError('Wrong Kotlin source in component for $path');
        return text;
      });
      m.accept(OffsetAudit(m, expected.length));
    }
  }
  if (component.mainMethod == null || owned.isEmpty) throw StateError('Missing Kotlin program or entry');
  verifyComponent(
    NoneTarget(const TargetFlags()),
    VerificationStage.afterModularTransformations,
    component,
    skipPlatform: true,
    librarySkipFilter: (lib) => !owned.contains(lib),
  );
  final byFile = countBodies(component);
  return {
    'byFile': byFile,
    'bodies': byFile.values.fold<int>(0, (int a, b) => a + b),
    'classes': classes,
    'constructors': constructors,
    'libraries': owned.length,
    'entry': component.mainMethod!.fileUri.pathSegments.last,
  };
}

class OffsetAudit extends RecursiveVisitor {
  final Member member;
  final int length;
  OffsetAudit(this.member, this.length);
  @override
  void defaultNode(Node node) {
    if (node is TreeNode) {
      for (final offset in node.fileOffsetsIfMultiple ?? [node.fileOffset]) {
        if (offset < TreeNode.noOffset || offset > length) {
          throw StateError(
            'Invalid ${node.runtimeType} offset $offset for ${member.name} in ${member.fileUri} ($length)',
          );
        }
      }
    }
    super.defaultNode(node);
  }
}

Map<String, Object> auditAot(Component c) {
  final files = <String>{};
  var retained = 0;
  for (final lib in c.libraries) {
    for (final m in members(lib)) {
      if (kotlin(m.fileUri) && (m.function?.body != null || m is Field)) {
        retained++;
        files.add(m.fileUri.pathSegments.last);
      }
    }
  }
  if (retained == 0 || c.mainMethod == null) throw StateError('No Kotlin implementation in the AOT input');
  return {'files': files.toList()..sort(), 'members': retained};
}
