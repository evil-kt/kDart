part of 'analyze.dart';

/// A curated view of a library's actual exports. The manifest selects names;
/// types, parameter labels, requiredness and source positions come from Analyzer.
class SurfaceProjection extends Projection {
  SurfaceProjection(super.libraries, this.prefix, this.spec, this.api);

  final String prefix;
  final Json spec;
  final LibraryElement api;
  final Map<String, InterfaceElement> opaque = {};

  InterfaceElement exported(String name) {
    final element = api.exportNamespace.get2(name);
    if (element is! InterfaceElement) {
      throw StateError('$prefix does not export the type $name');
    }
    return element;
  }

  Json reference(String name, [bool nullable = false]) => {
    'library': prefix,
    'name': name,
    'nullable': nullable,
  };

  // Compare resolved identities, not just the spelling in a user's Dart file.
  Json? notifier(InterfaceType t, Json Function(DartType) project) {
    final name = t.element.name;
    if (spec['dsl'] != 'kflutter' ||
        !const {
          'Listenable',
          'ValueListenable',
          'ChangeNotifier',
          'ValueNotifier',
        }.contains(name) ||
        api.exportNamespace.get2(name!) != t.element) {
      return null;
    }
    return {
      'notifier': name,
      if (t.typeArguments.isNotEmpty) 'value': project(t.typeArguments.single),
      'nullable': t.nullabilitySuffix == NullabilitySuffix.question,
    };
  }

  @override
  Json type(DartType t) {
    if (t is InterfaceType) {
      final native = notifier(t, type);
      if (native != null) return native;
    }
    if (t is InterfaceType && !t.element.library.isDartCore) {
      final name = t.element.name;
      if (name == null ||
          t.typeArguments.isNotEmpty ||
          exported(name) != t.element) {
        throw UnsupportedError('Not an unambiguous exported type: $t');
      }
      opaque[name] = t.element;
      return reference(name, t.nullabilitySuffix == NullabilitySuffix.question);
    }
    return super.type(t);
  }

  Json constructor(String alias, Json item) {
    final target = item['target'] as String? ?? alias;
    final parts = target.split('.');
    final owner = exported(parts.first);
    final ExecutableElement? ctor = parts.length == 1
        ? owner.unnamedConstructor
        : owner.getNamedConstructor(parts.last) ?? owner.getMethod(parts.last);
    if (ctor == null ||
        !ctor.isPublic ||
        parts.length > 2 ||
        (ctor is MethodElement && !ctor.isStatic)) {
      throw StateError('Missing public constructor or static factory $target');
    }
    final wanted = (item['parameters'] as List).cast<String>().toSet();
    final parameters = <Json>[];
    for (final param in ctor.formalParameters) {
      if (!wanted.remove(param.name)) {
        if (param.isRequired) {
          throw StateError('Missing required $target.${param.name}');
        }
        continue;
      }
      if (param.isOptionalPositional) {
        throw UnsupportedError(
          '$target.${param.name}: optional positional parameter',
        );
      }
      parameters.add({
        'name': param.name,
        'type': type(param.type),
        'named': param.isNamed,
        'optional': !param.isRequired,
      });
    }
    if (wanted.isNotEmpty) {
      throw StateError('$target has no parameters $wanted');
    }
    return {
      ...symbol(ctor),
      'offset': ctor.firstFragment.offset,
      'source': owner.library.uri.toString(),
      'name': alias,
      'target': target,
      'kind': ctor is MethodElement ? 'function' : 'constructor',
      'type': type(ctor.returnType),
      'parameters': parameters,
    };
  }

  Json constant(String alias, String target) {
    final parts = target.split('.');
    final field = exported(parts.first).getField(parts.last);
    if (parts.length != 2 ||
        field == null ||
        !field.isConst ||
        !field.isStatic ||
        !field.isPublic) {
      throw StateError('Missing static constant $target');
    }
    return {
      ...symbol(field),
      'source': field.library.uri.toString(),
      'name': alias,
      'target': target,
      'kind': 'constant',
      'type': type(field.type),
      'parameters': [],
    };
  }

  @override
  Json library(String name, LibraryElement library) {
    final functions = [
      for (final fn in library.topLevelFunctions.where((f) => f.isPublic))
        function(fn),
      for (final e in (spec['constructors'] as Json).entries)
        constructor(e.key, e.value as Json),
      for (final e in (spec['constants'] as Json).entries)
        constant(e.key, e.value as String),
    ];
    for (final e in (spec['lists'] as Json).entries) {
      final element = type(exported(e.value as String).thisType);
      functions.add({
        'name': e.key,
        'kind': 'list',
        'target': e.value,
        'type': {'list': element, 'nullable': false},
        'parameters': [
          {'name': 'items', 'type': element, 'vararg': true},
        ],
      });
    }
    // Resolve only requested getters. Reading their types can add further
    // opaque interfaces, so finish this pass before iterating over opaque.
    final members = <String, List<Json>>{};
    final getters = spec['getters'] as Json? ?? {};
    for (final entry in getters.entries) {
      final owner = exported(entry.key);
      opaque[entry.key] = owner;
      final fields = members[entry.key] = [];
      for (final name in (entry.value as List).cast<String>()) {
        final getter = owner.getGetter(name);
        if (getter == null || !getter.isPublic || getter.isStatic) {
          throw StateError('Missing instance getter ${entry.key}.$name');
        }
        fields.add({
          ...symbol(getter),
          'source': getter.library.uri.toString(),
          'type': type(getter.returnType),
        });
      }
    }
    return {
      'schema': 1,
      'library': name,
      if (spec['dsl'] != null) 'dsl': spec['dsl'],
      'functions': functions,
      'classes': [
        for (final e in opaque.entries)
          {
            ...symbol(e.value),
            'source': e.value.library.uri.toString(),
            'opaque': true,
            if (members.containsKey(e.key)) 'fields': members[e.key],
            'supertypes': [
              for (final parent in e.value.allSupertypes)
                if (opaque[parent.element.name] == parent.element)
                  parent.element.name,
            ],
          },
      ],
    };
  }
}
