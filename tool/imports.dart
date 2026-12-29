part of 'analyze.dart';

// Kotlin syntax selects roots and possible member names. Every signature,
// including transitive types, is read from a resolved Analyzer element.
class _Module {
  _Module(this.pkg, this.uri, this.library);
  final String pkg;
  final String uri;
  final LibraryElement library;
  final selected = <String>{};
  final members = <String>[];
  final origins = <Json>[];
  final content = <String, Json>{};
  Element? lookup(String name) => library.exportNamespace.get2(name);
  void add(
    String text,
    Element e, {
    String? owner,
    String? alias,
    String? requiredScope,
  }) {
    members.add(text);
    final part = e.firstFragment;
    final uri = part.libraryFragment?.source.uri;
    final at = part.nameOffset ?? part.offset;
    if (uri != null && at >= 0) {
      origins.add({
        'name': alias ?? e.name,
        'source': uri.toString(),
        'offset': at,
        if (owner != null) 'owner': owner,
        if (requiredScope != null) 'requiredScope': requiredScope,
      });
    }
  }
}

class ImportProjection {
  ImportProjection(this.session, this.dir, this.request);
  final AnalysisSession session;
  final String dir;
  final Json request;
  late final names = (request['inheritedNames'] as List).cast<String>().toSet();
  late final wildcardNames = request['wildcardNames'] as Json;
  late final selectors = (request['selectors'] as List).cast<String>().toSet();
  late final constructedBases = (request['constructedBases'] as List)
      .cast<String>()
      .toSet();
  late final bases = (request['bases'] as List).cast<String>().toSet();
  late final flutter = request['flutter'] == true;
  final modules = <String, _Module>{};
  final home = <InterfaceElement, _Module>{};
  final pending = <InterfaceElement>[];
  bool second = false;
  final explicit = <String, Set<String>>{};
  final calls = <String, List<Json>>{};
  final skipped = <String>{};
  final direct = <Element>{};
  final signatures = <InterfaceElement, Map<String, Set<int>>>{};
  final overridesVoid = <ExecutableElement>{};
  final asyncMembers = <String>[];
  final dsl = <String>[];
  final _valid = RegExp(r'^[A-Za-z_][A-Za-z0-9_]*$');

  String quote(String name) {
    if (!_valid.hasMatch(name)) throw UnsupportedError('Dart identifier $name');
    return '`$name`';
  }

  Future<_Module> load(String pkg) async {
    final cached = modules[pkg];
    if (cached != null) return cached;
    final parts = pkg.split('.');
    if (parts.length < 2 || !parts.every(_valid.hasMatch))
      throw StateError('Invalid Dart import: $pkg');
    String uri;
    LibraryElement library;
    if (parts.first == 'local' || pkg == 'dart.kflutter') {
      uri = '${parts.skip(1).join('/')}.dart';
      final f = p.join(dir, uri);
      if (!File(f).existsSync())
        throw StateError('Missing local Dart library $uri');
      final result = await session.getResolvedLibrary(f);
      if (result is! ResolvedLibraryResult)
        throw StateError('Cannot resolve $uri');
      library = result.element;
    } else {
      uri = parts.first == 'dart'
          ? 'dart:${parts.skip(1).join('.')}'
          : 'package:${parts[1]}/${parts.length == 2 ? parts[1] : parts.skip(2).join('/')}.dart';
      final result = await session.getLibraryByUri(uri);
      if (result is! LibraryElementResult) {
        throw StateError(
          'Cannot resolve $uri imported via $pkg. Check pubspec.yaml and the library path.',
        );
      }
      library = result.element;
    }
    return modules[pkg] = _Module(pkg, uri, library);
  }

  Future<List<Json>> resolve() async {
    for (final call in (request['calls'] as List).cast<Json>()) {
      (calls[call['name'] as String] ??= []).add(call);
    }
    final roots = <String, Set<String>>{};
    for (final item in (request['imports'] as List).cast<Json>()) {
      final path = item['path'] as String;
      final wildcard = item['wildcard'] == true;
      final pkg = wildcard ? path : path.substring(0, path.lastIndexOf('.'));
      final key = path.split('.').last;
      if (!wildcard) (explicit[pkg] ??= {}).add(key);
      (roots[pkg] ??= {}).addAll(
        wildcard ? (wildcardNames[pkg] as List).cast<String>() : [key],
      );
    }
    // The DSL itself uses real public Widget types even in a file that only
    // imports kflutter.*. Include its own references as dependencies.
    if (flutter) {
      final framework = roots.containsKey('pub.material_ui')
          ? 'pub.material_ui'
          : 'dart.kflutter';
      (roots[framework] ??= {}).addAll(
        (request['dslTypes'] as List).cast<String>(),
      );
    }
    for (final pkg in roots.keys.toList()..sort()) {
      final mod = await load(pkg);
      mod.selected.addAll(roots[pkg]!);
    }
    final selected = <Element, _Module>{};
    for (final mod in modules.values) {
      for (final name in mod.selected.toList()..sort()) {
        final e = mod.lookup(name);
        final requested = explicit[mod.pkg]?.contains(name) == true;
        if (e == null || !e.isPublic) {
          if (requested) throw StateError('${mod.uri} does not export $name');
          continue;
        }
        if (!requested &&
            mod.library.isDartCore &&
            coreTypes.containsKey(name) &&
            !{'int', 'double'}.contains(name))
          continue;
        if (e is InterfaceElement && _isFuture(e)) continue;
        if (e is InterfaceElement &&
            e.library.isDartCore &&
            name == 'Exception')
          continue;
        if (requested || !selected.containsKey(e)) selected[e] = mod;
      }
    }
    direct.addAll(selected.keys);
    for (final entry in selected.entries) {
      if (entry.key case final InterfaceElement e) register(e, entry.value);
    }
    for (final entry in selected.entries) {
      final e = entry.key, mod = entry.value;
      if (e is TopLevelFunctionElement)
        emit(mod, e, () => function(e, top: true));
      if (e is GetterElement) emit(mod, e, () => property(e, top: true));
      if (e is TypeAliasElement)
        emit(
          mod,
          e,
          () =>
              'typealias ${quote(e.name!)}${parameters(e.typeParameters)} = ${type(e.aliasedType)}',
        );
    }
    final async = await load('dart.async');
    projectAsync(async);
    await load('dart.core');
    if (modules.containsKey('dart.core')) coreExtensions(modules['dart.core']!);
    if (modules.containsKey('dart.js_interop'))
      jsExtensions(modules['dart.js_interop']!);
    // Discover the signature closure before choosing nominal supertypes. A
    // parameter can introduce a base type *after* its subtype was requested.
    for (var i = 0; i < pending.length; i++) {
      final e = pending[i];
      declare(e, home[e]!);
    }
    second = true;
    for (var i = 0; i < pending.length; i++) {
      final e = pending[i];
      declare(e, home[e]!);
    }
    for (final entry in selected.entries) {
      final e = entry.key, owner = entry.value;
      if (e is! InterfaceElement) continue;
      for (final mod in modules.values) {
        if (identical(mod, owner) ||
            !mod.selected.contains(e.name) ||
            mod.lookup(e.name!) != e)
          continue;
        if (explicit[mod.pkg]?.contains(e.name) != true) continue;
        final vars = arguments(e.typeParameters.map((p) => quote(p.name!)));
        mod.add(
          'typealias ${quote(e.name!)}$vars = ${owner.pkg}.${quote(e.name!)}$vars',
          e,
        );
      }
    }
    if (flutter) {
      for (final name in (request['dslTypes'] as List).cast<String>()) {
        final element =
            modules['pub.material_ui']?.lookup(name) ??
            modules['dart.kflutter']?.lookup(name);
        if (element is InterfaceElement && home.containsKey(element))
          dsl.add('${home[element]!.pkg}.$name');
      }
    }
    return [
      for (final mod in modules.values)
        if (mod.members.isNotEmpty || roots.containsKey(mod.pkg))
          {
            'package': mod.pkg,
            'uri': mod.uri,
            'origins': mod.origins,
            if (mod.content.isNotEmpty) 'content': mod.content,
            'body': mod.members.join('\n'),
          },
    ];
  }

  void emit(_Module mod, Element e, String Function() render, {String? alias}) {
    try {
      mod.add(render(), e, alias: alias);
    } on UnsupportedError catch (err) {
      if (explicit[mod.pkg]?.contains(e.name) == true) rethrow;
      skipped.add('${mod.uri}#${e.name}: $err');
    }
  }

  _Module register(InterfaceElement e, [_Module? root]) {
    if (home[e] case final mod?) return mod;
    final n = e.name;
    if (n == null || !e.isPublic)
      throw UnsupportedError('Private Dart type $e');
    var mod = root;
    for (final other in modules.values) {
      if (mod != null) break;
      if (other.lookup(n) == e) mod = other;
    }
    if (mod == null) {
      final uri = e.library.uri;
      if (uri.scheme == 'dart') {
        mod = modules.putIfAbsent(
          'dart.${uri.path}',
          () => _Module('dart.${uri.path}', uri.toString(), e.library),
        );
      } else if (uri.scheme == 'package') {
        final path = uri.path.replaceFirst(RegExp(r'\.dart$'), '').split('/');
        final pkg =
            'pub.${path.map((s) => s == 'object' ? '_object' : s).join('.')}';
        mod = modules.putIfAbsent(
          pkg,
          () => _Module(pkg, uri.toString(), e.library),
        );
      } else {
        throw UnsupportedError(
          'Import the library declaring $n (${e.library.uri})',
        );
      }
    }
    home[e] = mod;
    pending.add(e);
    return mod;
  }

  static const coreTypes = {
    'int': 'Int',
    'bool': 'Boolean',
    'String': 'String',
    'double': 'Double',
    'num': 'Number',
    'Object': 'Any',
    'List': 'List',
    'Iterable': 'Iterable',
    'Map': 'Map',
    'Set': 'Set',
    'Never': 'Nothing',
    'Exception': 'Exception',
  };
  bool framework(InterfaceElement e) =>
      flutter &&
      (e.library.uri.toString().startsWith('package:flutter/') ||
          e.library.uri.toString().startsWith('package:listen/'));

  bool _isFuture(InterfaceElement e) =>
      e.library.uri.toString() == 'dart:async' && e.name == 'Future';
  String arguments(Iterable<String> list) =>
      list.isEmpty ? '' : '<${list.join(', ')}>';
  String parameters(List<TypeParameterElement> params) => arguments(
    params.map((p) {
      final bound = p.bound;
      return quote(p.name!) + (bound == null ? '' : ' : ${type(bound)}');
    }),
  );
  String type(DartType t) {
    final suffix = t.nullabilitySuffix == NullabilitySuffix.question ? '?' : '';
    if (t is DynamicType) return 'Any?';
    if (t is VoidType) return 'Unit';
    if (t is NeverType) return 'Nothing$suffix';
    if (t is TypeParameterType) return '${quote(t.element.name!)}$suffix';
    if (t is FunctionType) {
      if (t.typeParameters.isNotEmpty ||
          t.formalParameters.any((p) => p.isNamed)) {
        throw UnsupportedError('Named or polymorphic callback $t');
      }
      final arg = t.formalParameters.map((p) => type(p.type)).join(', ');
      return '(($arg) -> ${type(t.returnType)})$suffix';
    }
    if (t is! InterfaceType) throw UnsupportedError('Dart type $t');
    final e = t.element;
    final n = e.name!;
    final uri = e.library.uri.toString();
    if (uri == 'dart:async' && n == 'FutureOr') {
      final inner = type(t.typeArguments.single);
      return inner.endsWith('?') ? inner : '$inner$suffix';
    }
    if (uri == 'dart:typed_data' && n == 'Uint8List') return 'List<Int>$suffix';
    if (uri == 'dart:core' && n == 'Function')
      return 'kotlin.Function<*>$suffix';
    final args =
        framework(e) &&
            n == 'State' &&
            t.typeArguments.firstOrNull?.getDisplayString() == 'StatefulWidget'
        ? '<*>'
        : arguments(t.typeArguments.map(type));
    if (e.library.isDartCore && coreTypes.containsKey(n))
      return '${coreTypes[n]}$args$suffix';
    if (_isFuture(e)) return 'kdart.Future$args$suffix';
    if (flutter &&
        (uri.startsWith('package:listen/') ||
            uri.startsWith('package:flutter/')) &&
        const {'Listenable', 'ValueListenable', 'ValueNotifier'}.contains(n))
      return 'kflutter.$n$args$suffix';
    final mod = register(e);
    return '${mod.pkg}.${quote(n)}$args$suffix';
  }

  List<FormalParameterElement> selectedParameters(
    ExecutableElement fn,
    String key, {
    bool full = false,
  }) {
    final uses = calls[key] ?? const [];
    final requested = {
      for (final use in uses) ...(use['named'] as List).cast<String>(),
    };
    final all = fn.formalParameters;
    final trailing = uses.any((u) => u['trailingLambda'] == true);
    final trailingPos =
        trailing &&
        all.where((p) => !p.isNamed).lastOrNull?.type is FunctionType;
    final possible = all
        .where((p) => p.isNamed && p.type is FunctionType)
        .toList();
    final callback = trailing && possible.isNotEmpty ? possible.last : null;
    // An unlabelled block on a native container requests its children, not
    // the last incidental event (for example AppBar.notificationPredicate).
    final content = flutter && fn is ConstructorElement && hasChildren(fn);
    final last = content && callback?.isRequired != true ? null : callback;
    final chosen = <FormalParameterElement>[];
    for (final p in all) {
      if (trailingPos &&
          p.isNamed &&
          !requested.contains(p.name) &&
          !p.isRequired)
        continue;
      if (p.isRequired ||
          !p.isNamed ||
          p == last ||
          requested.contains(p.name) ||
          full ||
          all.length <= 5 ||
          (uses.any((u) => (u['positional'] as int) > chosen.length) &&
              all.every((x) => x.isNamed))) {
        chosen.add(p);
      }
    }
    if (last != null && chosen.remove(last)) chosen.add(last);
    return chosen;
  }

  String params(
    ExecutableElement fn,
    String key, {
    bool full = false,
    bool defaults = true,
    Map<String, String>? declarations,
  }) {
    final parts = <String>[];
    for (final p in selectedParameters(fn, key, full: full)) {
      final label = p.name;
      if (label == null) throw UnsupportedError('Unnamed parameter in $key');
      try {
        final marker = p.isNamed ? '@kdart.DartNamed ' : '';
        final defaultValue = p.isRequired || !defaults ? '' : ' = TODO()';
        // ARGB literals include the unsigned top bit. Both Kotlin widths
        // lower to the same Dart int representation.
        final valueType =
            key == 'Color' &&
                fn.library.uri.toString() == 'dart:ui' &&
                p.type.isDartCoreInt
            ? 'Long'
            : type(p.type);
        parts.add('$marker${quote(label)}: $valueType$defaultValue');
        declarations?[label] = parts.last;
      } on UnsupportedError {
        if (p.isRequired ||
            (calls[key] ?? const []).any(
              (u) => (u["named"] as List).contains(label),
            ))
          rethrow;
        skipped.add('$key.$label: unsupported optional parameter');
      }
    }
    return parts.join(', ');
  }

  String function(
    ExecutableElement f, {
    bool top = false,
    String? receiver,
    String? alias,
    String? paramsKey,
    List<TypeParameterElement>? generics,
    DartType? returns,
    bool inherited = false,
    bool base = false,
  }) {
    final name = alias ?? f.name!;
    final vars = parameters(generics ?? f.typeParameters);
    final pieces = <String, String>{};
    final args = params(
      f,
      paramsKey ?? name,
      defaults: !inherited,
      declarations: pieces,
    );
    final result = overridesVoid.contains(f.baseElement)
        ? 'Any?'
        : type(returns ?? f.returnType);
    final modifier = top
        ? (f is ConstructorElement && f.isConst
              ? '@kdart.DartConst external '
              : 'external ')
        : f is ConstructorElement
        ? '@kdart.DartFactory '
        : inherited
        ? 'override '
        : base
        ? 'open '
        : '';
    final recv = receiver == null ? '' : '$receiver.';
    final signature =
        '${modifier}fun $vars $recv${quote(name)}($args): $result${top ? '' : ' = TODO()'}';
    if (flutter && f is ConstructorElement && !second) {
      discoverContent(f, name, top, pieces, vars, result);
    }
    if (flutter && f is ConstructorElement) {
      final owner = f.enclosingElement;
      final key = '${owner.name}_${f.name}';
      if (home[owner]?.content.containsKey(key) == true)
        return '$signature\n/*content:$key*/';
    }
    return signature;
  }

  String property(
    GetterElement g, {
    bool top = false,
    bool inherited = false,
    bool base = false,
    String? receiver,
  }) {
    final name = g.name!;
    final writable = g.variable.setter?.isPublic == true;
    final modifier = inherited
        ? 'override '
        : base
        ? 'open '
        : '';
    final recv = receiver == null ? '' : '$receiver.';
    final result =
        g.library.isDartCore &&
            g.name == 'millisecondsSinceEpoch' &&
            g.returnType.isDartCoreInt
        ? 'Long'
        : type(g.returnType);
    return '$modifier${writable ? 'var' : 'val'} $recv${quote(name)}: $result get() = TODO()${writable ? '\n    set(value) {}' : ''}';
  }

  void declare(InterfaceElement e, _Module mod) {
    final n = e.name!;
    final isException = e.thisType.allSupertypes.any(
      (p) =>
          p.element.library.isDartCore &&
          {'Exception', 'Error'}.contains(p.element.name),
    );
    final mixin =
        e is MixinElement ||
        (e is ClassElement &&
            e.isMixinClass &&
            !constructedBases.contains(n) &&
            bases.contains(n));
    final base =
        !mixin &&
        (bases.contains(n) ||
            isException ||
            e.thisType.allSupertypes.any(
              (p) =>
                  bases.contains(p.element.name) &&
                  framework(p.element) &&
                  p.element.name == 'State',
            ));
    final ctor = e.unnamedConstructor;
    final hasCtor =
        ctor != null &&
        ctor.isPublic &&
        (e is! ClassElement || !e.isAbstract || ctor.isFactory || base);
    final vars = parameters(e.typeParameters);
    final ancestors = e.thisType.allSupertypes;
    final supers = <String>{};
    final parents = <InterfaceType>[];
    if (isException) supers.add('Exception()');
    for (final parent in ancestors) {
      final cls = parent.element;
      if (cls.library.isDartCore &&
          (coreTypes.containsKey(cls.name) || cls.name == 'Error'))
        continue;
      // The superclass constraint of a Dart mixin is fulfilled by the
      // Kotlin host class. It must not become a second concrete superclass.
      if (mixin &&
          bases.contains(n) &&
          e.thisType.superclassConstraints.any((t) => t.element == cls))
        continue;
      if (!home.containsKey(cls) &&
          cls.name != 'Widget' &&
          cls.name != 'Listenable' &&
          cls.name != 'TickerProvider' &&
          cls.name != 'JSAny' &&
          cls.name != 'JSObject')
        continue;
      if (bases.contains(cls.name) && cls is! MixinElement) {
        if (base && framework(cls) && cls.name == 'State') {
          // Concrete engine states share their State bound in the header;
          // an application-defined State keeps its exact widget argument.
          final bound = cls.typeParameters.single.bound!;
          supers.add('${register(cls).pkg}.State<${type(bound)}>()');
        }
        continue;
      }
      if (parents.any((p) => p.allSupertypes.any((s) => s.element == cls)))
        continue;
      if (framework(cls) && cls.name == 'Listenable') {
        supers.add('kflutter.Listenable');
        continue;
      }
      if (parent.element.isPublic) {
        try {
          supers.add(type(parent));
          parents.add(parent);
        } on UnsupportedError {
          continue;
        }
      }
    }
    if (flutter &&
        n == 'Widget' &&
        e.library.uri.toString().startsWith('package:flutter/'))
      supers.add('kflutter.Element');
    if (flutter &&
        n == 'ChangeNotifier' &&
        e.library.uri.toString().startsWith('package:listen/')) {
      supers.add('kflutter.ChangeNotifier');
    }
    final decl = base ? 'open class' : 'interface';
    final tag = base && ctor?.isConst == true
        ? '@kdart.DartConst '
        : mixin
        ? '@kdart.DartMixin '
        : '';
    final args = base
        ? (hasCtor
              ? '(${params(ctor, n, full: true)})'
              : ' private constructor()')
        : '';
    final suffix = supers.isEmpty ? '' : ' : ${supers.join(', ')}';
    final body = <String>[], statics = <String>[];
    final signaturesHere = signatures[e] ??= {};
    final seen = <String>{
      'hashCode',
      'runtimeType',
      'toString',
      'noSuchMethod',
      'equals',
    };
    final inheritedMembers = <String>{};
    for (final t in parents) {
      for (final base in [t, ...t.allSupertypes]) {
        for (final member in [...base.getters, ...base.methods]) {
          if (member.isPublic && !member.isStatic)
            inheritedMembers.add(member.name!);
        }
      }
    }
    void member(
      ExecutableElement member,
      String Function() render, {
      String? alias,
    }) {
      final name = alias ?? member.name!;
      try {
        final text = render();
        (member.isStatic || member is ConstructorElement ? statics : body).add(
          text,
        );
        final frag = member.firstFragment;
        if (second)
          mod.origins.add({
            'name': name,
            'owner': n,
            'source': frag.libraryFragment.source.uri.toString(),
            if (alias != null) 'target': member.name,
            'offset': frag.nameOffset ?? frag.offset,
          });
      } on UnsupportedError catch (err) {
        skipped.add('$n.$name: $err');
      }
    }

    if (!second &&
        !base &&
        hasCtor &&
        direct.contains(e) &&
        !coreTypes.containsKey(n)) {
      emit(
        mod,
        ctor,
        () => function(
          ctor,
          top: true,
          alias: n,
          generics: e.typeParameters,
          returns: e.thisType,
        ),
        alias: n,
      );
    }
    if (direct.contains(e)) {
      for (final c in e.constructors) {
        if (c.isPublic && c.name != 'new' && selectors.contains(c.name)) {
          member(
            c,
            () => function(c, generics: e.typeParameters, returns: e.thisType),
          );
        }
      }
    }
    for (final t in [e.thisType, ...ancestors]) {
      if (t.element.library.isDartCore &&
          t.element != e &&
          t.element.name != 'Iterable')
        continue;
      for (final m in <ExecutableElement>[...t.getters, ...t.methods]) {
        final key = m.name;
        if (!seen.contains(key) &&
            t.element == e &&
            m is MethodElement &&
            m.isOperator &&
            {'-', '[]'}.contains(key) &&
            m.formalParameters.length == 1) {
          final op = key == '-' ? 'minus' : 'get';
          member(m, () => 'operator ${function(m, alias: op)}', alias: op);
          seen.add(key!);
        }
        if (key == null ||
            !m.isPublic ||
            !(selectors.contains(key) || base && names.contains(key)) ||
            !_valid.hasMatch(key))
          continue;
        if (isException && key == 'message') continue;
        if (key == 'createState' &&
            n != 'StatefulWidget' &&
            ancestors.any(
              (p) => framework(p.element) && p.element.name == 'StatefulWidget',
            ))
          continue;
        if (!m.isStatic &&
            mixin &&
            bases.contains(n) &&
            e.thisType.superclassConstraints.any(
              (constraint) =>
                  constraint.element.getMethod(key) != null ||
                  constraint.element.getGetter(key) != null,
            ))
          continue;
        if (base &&
            ancestors.any(
              (s) =>
                  framework(s.element) &&
                  s.element.name == 'State' &&
                  (s.element.getMethod(key) != null ||
                      s.element.getGetter(key) != null),
            ))
          continue;
        if (m.isStatic && (t.element != e || !direct.contains(e))) continue;
        if (!seen.add(key)) continue;
        var inherited = !m.isStatic && inheritedMembers.contains(key);
        if (m is MethodElement && !m.isStatic) {
          final shape = selectedParameters(m, key).length;
          (signaturesHere[key] ??= {}).add(shape);
          if (inherited && second) {
            inherited = parents.any(
              (p) => [p, ...p.allSupertypes].any(
                (p) => signatures[p.element]?[key]?.contains(shape) == true,
              ),
            );
          }
          if (m.returnType is! VoidType) {
            for (final p in ancestors) {
              final method = p.element.getMethod(key);
              if (method != null && method.returnType is VoidType)
                overridesVoid.add(method.baseElement);
            }
          }
        }
        if (inherited && t.element != e && parents.length == 1) continue;
        member(
          m,
          () => m is GetterElement
              ? property(m, base: base && !m.isStatic, inherited: inherited)
              : function(m, base: base && !m.isStatic, inherited: inherited),
        );
        if (e.library.uri.toString() == 'dart:async' &&
            n == 'Completer' &&
            key == 'complete' &&
            m.formalParameters.firstOrNull?.type.isDartAsyncFutureOr == true) {
          final p = m.formalParameters.first.type as InterfaceType;
          body.add(
            'fun complete(value: kdart.Future<${type(p.typeArguments.single)}>) {}',
          );
        }
      }
    }
    if (statics.isNotEmpty)
      body.add(
        'companion object {\n        ${statics.join('\n        ')}\n    }',
      );
    if (second)
      mod.add(
        '$tag$decl ${quote(n)}$vars$args$suffix {\n    ${body.join('\n    ')}\n}',
        e,
        requiredScope: placement(e),
      );
  }

  void projectAsync(_Module mod) {
    final future = mod.lookup('Future') as InterfaceElement;
    for (final method in future.methods) {
      if (!selectors.contains(method.name) ||
          method.isStatic ||
          !method.isPublic)
        continue;
      // The Kotlin handle is covariant. A fallback returning T is an input
      // to Future.timeout, where Dart enforces the callback result type.
      final text = function(method);
      asyncMembers.add(text.replaceAll('-> `T`)', '-> @UnsafeVariance `T`)'));
    }
    if (selectors.contains('ignore')) {
      final ext = mod.lookup('FutureExtensions') as ExtensionElement;
      asyncMembers.add(function(ext.getMethod('ignore')!));
    }
    final factories = <String>[];
    for (final ctor in future.constructors) {
      if (!ctor.isPublic ||
          !selectors.contains(ctor.name) ||
          ctor.name == 'new')
        continue;
      if (!calls.containsKey(ctor.name)) continue;
      factories.add(
        function(
          ctor,
          generics: future.typeParameters,
          returns: future.thisType,
        ),
      );
    }
    if (factories.isNotEmpty)
      asyncMembers.add(
        'companion object {\n        ${factories.join('\n        ')}\n    }',
      );
  }

  void coreExtensions(_Module mod) {
    for (final name in ['String', 'double', 'int', 'List']) {
      final e = mod.lookup(name) as InterfaceElement;
      final receiver = name == 'List' ? 'MutableList<E>' : coreTypes[name]!;
      for (final method in e.methods) {
        final key = method.name;
        if (key == null ||
            !selectors.contains(key) ||
            method.isStatic ||
            !method.isPublic ||
            !_valid.hasMatch(key))
          continue;
        if ({
          'substring',
          'toString',
          'get',
          'add',
          'contains',
          'indexOf',
          'compareTo',
          'remove',
          'clear',
        }.contains(key))
          continue;
        emit(
          mod,
          method,
          () => function(
            method,
            top: true,
            receiver: receiver,
            generics: [...e.typeParameters, ...method.typeParameters],
          ),
        );
      }
    }
  }

  void jsExtensions(_Module mod) {
    for (final ext
        in mod.library.exportNamespace.definedNames2.values
            .whereType<ExtensionElement>()) {
      for (final m in <ExecutableElement>[...ext.getters, ...ext.methods]) {
        if (!selectors.contains(m.name) ||
            !{'toDart', 'toJS', 'jsify'}.contains(m.name))
          continue;
        final target = ext.extendedType;
        if (target is! InterfaceType) continue;
        if (!{
          'String',
          'Object',
          'JSString',
          'JSUint8Array',
          'JSPromise',
        }.contains(target.element.name))
          continue;
        emit(mod, m, () {
          final receiver = type(target);
          if (m is GetterElement) {
            return 'val ${parameters(ext.typeParameters)} $receiver.${quote(m.name!)}: ${type(m.returnType)} get() = TODO()';
          }
          return function(
            m,
            top: true,
            receiver: receiver,
            generics: [...ext.typeParameters, ...m.typeParameters],
          );
        });
      }
    }
  }
}
