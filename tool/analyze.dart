import 'dart:convert';
import 'dart:io';

import 'package:analyzer/dart/analysis/analysis_context_collection.dart';
import 'package:analyzer/dart/analysis/results.dart';
import 'package:analyzer/dart/analysis/utilities.dart';
import 'package:analyzer/dart/ast/ast.dart';
import 'package:analyzer/dart/ast/visitor.dart';
import 'package:analyzer/dart/element/element.dart';
import 'package:analyzer/dart/element/nullability_suffix.dart';
import 'package:analyzer/dart/element/type.dart';
import 'package:analyzer/diagnostic/diagnostic.dart';
import 'package:path/path.dart' as p;

import 'package:analyzer/dart/analysis/session.dart';

part 'surface.dart';
part 'imports.dart';
part 'widget_content.dart';

typedef Json = Map<String, Object?>;

class Projection {
  final Map<String, String> libraries;
  final SurfaceProjection? surface;
  Projection(this.libraries, {this.surface});

  Json type(DartType t) {
    if (t is InterfaceType && surface != null) {
      final native = surface!.notifier(t, type);
      if (native != null) return native;
    }
    if (t is InterfaceType && t.isDartCoreList) {
      return {
        'list': type(t.typeArguments.single),
        'nullable': t.nullabilitySuffix == NullabilitySuffix.question,
      };
    }
    if (t is FunctionType) {
      if (t.typeParameters.isNotEmpty ||
          t.formalParameters.any((p) => !p.isRequiredPositional)) {
        throw UnsupportedError('Expected a positional callback: $t');
      }
      return {
        'parameters': t.formalParameters.map((p) => type(p.type)).toList(),
        'returns': type(t.returnType),
        'nullable': t.nullabilitySuffix == NullabilitySuffix.question,
      };
    }
    final String library;
    final String name;
    if (t is VoidType) {
      library = 'dart_core';
      name = 'void';
    } else if (t is InterfaceType && t.typeArguments.isEmpty) {
      final element = t.element;
      final owner = element.library;
      final path = p.normalize(owner.firstFragment.source.fullName);
      if (owner.isDartCore) {
        library = 'dart_core';
      } else if (surface?.opaque[element.name] == element) {
        library = surface!.prefix;
      } else if (element.isPublic &&
          element is ClassElement &&
          libraries.containsKey(path)) {
        library = libraries[path]!;
      } else {
        throw UnsupportedError('Unbound type $t from $path');
      }
      name = element.name!;
    } else {
      throw UnsupportedError('Dart type $t');
    }
    return {
      'name': name,
      'library': library,
      'nullable': t.nullabilitySuffix == NullabilitySuffix.question,
    };
  }

  Json symbol(Element element) {
    final file = element.firstFragment.libraryFragment!.source.fullName;
    final root = p.dirname(libraries.keys.first);
    return {
      'name': element.name,
      'offset': element.firstFragment.nameOffset,
      'source': p.isWithin(root, file)
          ? p.split(p.relative(file, from: root)).join('/')
          : p.basename(file),
    };
  }

  Json function(ExecutableElement fn) {
    if (fn.typeParameters.isNotEmpty ||
        fn.formalParameters.any((p) => !p.isRequiredPositional)) {
      throw UnsupportedError(
        '${fn.name}: only required positional arguments are supported',
      );
    }
    return {
      ...symbol(fn),
      'type': type(fn.returnType),
      'parameters': [
        for (final param in fn.formalParameters)
          {'name': param.name, 'type': type(param.type)},
      ],
    };
  }

  Json klass(ClassElement cls) {
    if (cls.typeParameters.isNotEmpty) {
      throw UnsupportedError('Generic class ${cls.name}');
    }
    // Preserve the real Flutter protocol of non-generic application models.
    final protocols = <String, Json>{};
    if (surface != null) {
      for (final base in cls.allSupertypes) {
        final ref = surface!.notifier(base, type);
        if (ref != null) protocols[ref['notifier'] as String] = ref;
      }
      if (protocols.length > 1) protocols.remove('Listenable');
      if (protocols.containsKey('ValueNotifier')) {
        protocols.remove('ChangeNotifier');
        protocols.remove('ValueListenable');
      }
    }
    return {
      ...symbol(cls),
      if (protocols.isNotEmpty) 'protocols': protocols.values.toList(),
      if (surface?.spec['instanceMethods'] == true)
        'methods': [
          for (final method in cls.methods)
            if (method.isPublic && !method.isStatic && !method.isOperator)
              function(method),
        ],
      'fields': [
        for (final field in cls.fields)
          if (field.isPublic && !field.isStatic && field.getter != null)
            {
              ...symbol(
                field.firstFragment.nameOffset == null ? field.getter! : field,
              ),
              'writable': field.setter != null,
              'type': type(field.type),
            },
      ],
    };
  }

  Json library(String name, LibraryElement library) => {
    'schema': 1,
    'library': name,
    'classes': [
      for (final cls in library.classes.where((e) => e.isPublic)) klass(cls),
    ],
    'functions': [
      for (final fn in library.topLevelFunctions.where((e) => e.isPublic))
        function(fn),
    ],
  };
}

// A successfully resolved element is evidence of the actual target, including prefixed imports.
class Calls extends RecursiveAstVisitor<void> {
  final List<Json> calls;
  final String from;
  Calls(this.from, this.calls);

  @override
  void visitInstanceCreationExpression(InstanceCreationExpression node) {
    final target = node.constructorName.element;
    if (target != null && from == 'kotlin.g.dart') {
      calls.add({
        'from': from,
        'offset': node.offset,
        'to': target.library.uri.toString(),
        'name': target.enclosingElement.name,
        'type': node.staticType?.getDisplayString(),
      });
    }
    super.visitInstanceCreationExpression(node);
  }

  @override
  void visitMethodInvocation(MethodInvocation node) {
    final target = node.methodName.element;
    if (target is TopLevelFunctionElement) {
      final to = p.basename(target.library.firstFragment.source.fullName);
      if (to == 'kotlin.g.dart' || from == 'kotlin.g.dart') {
        calls.add({
          'from': from,
          'offset': node.methodName.offset,
          'to': to,
          'name': target.name,
          'type': node.staticType?.getDisplayString(),
        });
      }
    }
    super.visitMethodInvocation(node);
  }
}

Future<void> main(List<String> args) async {
  final dir = p.normalize(p.absolute(args[0]));
  final check = args[1] == 'verify';
  final files = args.skip(2).toList();
  final libraries = {
    for (final f in files) p.join(dir, f): p.basenameWithoutExtension(f),
  };
  final spec = File(p.join(dir, 'surface.json'));
  final surface = spec.existsSync()
      ? jsonDecode(spec.readAsStringSync()) as Json
      : null;
  final contexts = AnalysisContextCollection(includedPaths: [dir]);
  try {
    final declarations = <Json>[];
    final requests = File(p.join(dir, 'imports-request.json'));
    final auto = requests.existsSync()
        ? ImportProjection(
            contexts.contextFor(dir).currentSession,
            dir,
            jsonDecode(requests.readAsStringSync()) as Json,
          )
        : null;
    final generated = await auto?.resolve();
    final calls = <Json>[];
    var errors = 0;
    SurfaceProjection? projected;
    final paths = <String>{
      if (surface != null) p.join(dir, '${surface["library"]}.dart'),
      ...libraries.keys,
    };
    if (check) {
      paths.addAll(
        Directory(dir)
            .listSync()
            .whereType<File>()
            .map((f) => f.path)
            .where((path) => path.endsWith('.dart')),
      );
    }
    for (final path in paths) {
      final session = contexts.contextFor(path).currentSession;
      final result = await session.getResolvedLibrary(path);
      if (result is! ResolvedLibraryResult) {
        throw StateError('Cannot resolve $path: $result');
      }
      if (libraries.containsKey(path)) {
        final name = libraries[path]!;
        if (auto != null &&
            auto.flutter &&
            name == 'kflutter' &&
            surface == null) {
          // Preserve legacy local libraries that return a Flutter SDK type.
          projected = SurfaceProjection(libraries, name, {
            'dsl': 'kflutter',
            'instanceMethods': true,
          }, result.element);
          for (final e in auto.home.keys) {
            if (e.name != null &&
                result.element.exportNamespace.get2(e.name!) == e)
              projected.opaque[e.name!] = e;
          }
          declarations.add({
            'library': name,
            'schema': 1,
            'dsl': 'kflutter',
            'functions': [],
            'classes': [],
          });
        } else {
          if (surface != null && surface['library'] == name) {
            projected = SurfaceProjection(
              libraries,
              name,
              surface,
              result.element,
            );
          }
          final projection = projected?.prefix == name
              ? projected!
              : Projection(libraries, surface: projected);
          declarations.add(projection.library(name, result.element));
        }
      }
      if (!check) continue; // The first pass has no Kotlin implementation yet.
      for (final unit in result.units) {
        for (final diagnostic in unit.diagnostics) {
          if (diagnostic.severity != Severity.error) continue;
          final at = unit.lineInfo.getLocation(diagnostic.offset);
          stderr.writeln(
            '${p.basename(unit.path)}:${at.lineNumber}:${at.columnNumber} '
            '[${diagnostic.diagnosticCode.lowerCaseName}] ${diagnostic.message}',
          );
          errors++;
        }
        final source = p.split(p.relative(unit.path, from: dir)).join('/');
        unit.unit.accept(Calls(source, calls));
      }
    }
    final imports = <String, List<String>>{};
    // The analyzer cannot load a Kernel component as a source library.
    // Use its real parser to choose the import graph. The CFE binds reverse
    // calls against binary dependencies and reports their type errors.
    if (args[1] == 'kernel') {
      final target = jsonDecode(
        File(p.join(dir, 'target.json')).readAsStringSync(),
      ) as Json;
      final paths = {
        ...libraries.keys,
        p.normalize(p.join(dir, target['entry'] as String)),
      };
      for (final path in paths) {
        final file = File(path);
        if (!file.existsSync()) continue;
        final unit = parseString(
          content: file.readAsStringSync(),
          path: path,
          throwIfDiagnostics: false,
        ).unit;
        imports[p.basename(path)] = [
          for (final directive
              in unit.directives.whereType<NamespaceDirective>())
            if (directive.uri.stringValue case final String uri) uri,
        ];
      }
    }
    stdout.writeln(
      jsonEncode({
        'libraries': declarations,
        'calls': calls,
        if (imports.isNotEmpty) 'imports': imports,
        if (auto != null) ...{
          'generated': generated,
          'dslImports': auto.dsl,
          'asyncMembers': auto.asyncMembers.join('\n    '),
          'skipped': auto.skipped.toList(),
          'request': auto.request,
        },
      }),
    );
    if (errors != 0) exitCode = 1;
  } finally {
    await contexts.dispose();
  }
}
