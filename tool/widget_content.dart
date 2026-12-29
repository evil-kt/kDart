part of 'analyze.dart';

/// Extract facts from the resolved elements, never from constructor spellings.
/// KMR selects direct versus named content and checks cardinality.
extension WidgetContents on ImportProjection {
  InterfaceElement? get widgetRoot {
    final root = (modules['pub.material_ui'] ?? modules['dart.kflutter'])
        ?.lookup('Widget');
    return root is InterfaceElement && framework(root) ? root : null;
  }

  bool _subtype(DartType type, InterfaceElement root) {
    if (type is TypeParameterType) {
      final bound = type.element.bound;
      return bound is InterfaceType && _subtype(bound, root);
    }
    return type is InterfaceType &&
        (type.element == root ||
            type.allSupertypes.any((t) => t.element == root));
  }

  // Parent data is carried by the actual instantiated base across re-exports
  // and user subclasses. Spacer delegates to Expanded in its build method.
  String? placement(InterfaceElement owner) {
    if (!flutter) return null;
    if (owner.name == 'Spacer' && framework(owner)) return 'FlexScope';
    for (final parent in owner.allSupertypes) {
      if (parent.element.name != 'ParentDataWidget' ||
          !framework(parent.element))
        continue;
      final data = parent.typeArguments.singleOrNull;
      if (data is! InterfaceType || !framework(data.element)) continue;
      if (data.element.name == 'FlexParentData') return 'FlexScope';
      if (data.element.name == 'StackParentData') return 'StackScope';
    }
    return null;
  }

  bool hasChildren(ConstructorElement ctor) {
    final root = widgetRoot;
    if (root == null || !_subtype(ctor.enclosingElement.thisType, root))
      return false;
    return ctor.formalParameters.any((p) {
      final t = p.type;
      return p.isNamed &&
          (_subtype(t, root) ||
              t is InterfaceType &&
                  t.isDartCoreList &&
                  _subtype(t.typeArguments.single, root));
    });
  }

  void discoverContent(
    ConstructorElement ctor,
    String name,
    bool top,
    Map<String, String> declared,
    String vars,
    String result,
  ) {
    final owner = ctor.enclosingElement;
    final module = home[owner];
    final widget = widgetRoot;
    if (module == null || widget == null || !_subtype(owner.thisType, widget))
      return;

    // Do not change the overload set of a plain callback call. A named
    // "content" argument also requests the builder form without a trailing block.
    final uses = calls[name] ?? const [];
    if (uses.isNotEmpty &&
        !uses.any(
          (u) =>
              u['trailingLambda'] == true ||
              (u['named'] as List).any(
                (n) => n == 'content' || n == 'contentBlock',
              ),
        ))
      return;

    final slots = <Json>[];
    for (final p in ctor.formalParameters) {
      final slotName = p.name;
      if (slotName == null || p.isOptionalPositional) continue;
      final t = p.type;
      DartType value = t;
      var kind = 'SINGLE';
      final args = <String>[];
      if (t is InterfaceType && t.isDartCoreList) {
        value = t.typeArguments.single;
        kind = 'MANY';
      } else if (t is FunctionType) {
        if (t.typeParameters.isNotEmpty ||
            t.formalParameters.any((p) => !p.isRequiredPositional))
          continue;
        value = t.returnType;
        kind = 'BUILDER';
      }
      if (!_subtype(value, widget)) continue;
      try {
        if (t is FunctionType) {
          args.addAll(t.formalParameters.map((p) => type(p.type)));
        }
        final constrained = value is! InterfaceType || value.element != widget;
        // Keep specialised collections on the native signature rather than
        // constructing a List<Widget> where a narrower type is required.
        if (constrained && kind == 'MANY') continue;
        slots.add({
          'name': slotName,
          'offset': p.firstFragment.nameOffset,
          'kind': kind,
          'required': p.isRequired,
          'args': args,
          if (!p.isNamed) 'position': ctor.formalParameters.indexOf(p),
          'type': constrained
              ? type(value).replaceFirst(RegExp(r'\?$'), '')
              : 'kflutter.Element',
        });
      } on UnsupportedError catch (err) {
        skipped.add('${owner.name}.$slotName content: $err');
      }
    }
    if (slots.isEmpty) return;
    // A native slot may itself be named content (e.g. AlertDialog).
    var blockName = 'content';
    while (ctor.formalParameters.any((p) => p.name == blockName)) {
      blockName = '${blockName}Block';
    }

    // Layout restrictions follow the parent's nominal identity across exports.
    final hierarchy = [owner, ...owner.allSupertypes.map((s) => s.element)];
    bool derives(String n) => hierarchy.any((e) => e.name == n && framework(e));
    final scope = derives('Flex')
        ? 'FlexScope'
        : derives('Stack')
        ? 'StackScope'
        : 'UiScope';
    final key = '${owner.name}_${ctor.name}';
    final scopeName = 'KContent_$key';
    for (final slot in slots) {
      if (slot['offset'] != null) {
        module.origins.add({
          'owner': scopeName,
          'name': slot['name'],
          'offset': slot['offset'],
          'source': ctor.firstFragment.libraryFragment.source.uri.toString(),
        });
      }
    }
    module.content[key] = {
      'scopeName': scopeName,
      'blockName': blockName,
      'id': '${module.pkg}.$key',
      'name': name,
      'top': top,
      'scope': scope,
      'target': top ? owner.name : '${owner.name}.$name',
      'type': result,
      'vars': vars,
      'generics': arguments(owner.typeParameters.map((p) => quote(p.name!))),
      'slots': slots,
      'params': declared,
      'explicitContent': uses.any(
        (u) => (u['named'] as List).contains(blockName),
      ),
    };
  }
}
