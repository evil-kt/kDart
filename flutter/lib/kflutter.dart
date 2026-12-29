import 'package:material_ui/material_ui.dart';
export 'package:material_ui/material_ui.dart';
export 'package:flutter/foundation.dart'
    show Listenable, ValueListenable, ValueNotifier, ChangeNotifier;

export 'kstate.dart';

// Keep WidgetStateProperty and the Set<WidgetState> on the Flutter side.
// A null answer delegates to the base style, then to Flutter's theme.
ButtonStyle buttonBackground(
  ButtonStyle base,
  Color? Function(bool pressed, bool hovered, bool focused, bool disabled)
  resolve,
) => base.copyWith(
  backgroundColor: WidgetStateProperty.resolveWith<Color?>((states) {
    return resolve(
          states.contains(WidgetState.pressed),
          states.contains(WidgetState.hovered),
          states.contains(WidgetState.focused),
          states.contains(WidgetState.disabled),
        ) ??
        base.backgroundColor?.resolve(states);
  }),
);

// These ordinary Dart signatures are projected alongside the framework constructors.
Widget intState(
  int initial,
  Widget Function(int, void Function(int)) builder,
) => _StateHost<int>(initial, builder);

Widget boolState(
  bool initial,
  Widget Function(bool, void Function(bool)) builder,
) => _StateHost<bool>(initial, builder);

Widget stringState(
  String initial,
  Widget Function(String, void Function(String)) builder,
) => _StateHost<String>(initial, builder);

class _StateHost<T> extends StatefulWidget {
  final T initial;
  final Widget Function(T, ValueChanged<T>) builder;
  const _StateHost(this.initial, this.builder);

  @override
  State<_StateHost<T>> createState() => _HostState<T>();
}

class _HostState<T> extends State<_StateHost<T>> {
  late T value = widget.initial;

  void update(T next) {
    if (!mounted || next == value) return;
    setState(() => value = next);
  }

  @override
  Widget build(BuildContext context) => widget.builder(value, update);
}

/// Identity, not the Dart type or label, distinguishes keys of the same type.
class KEnvironmentKey<T> {
  final String name;
  final T Function()? _fallback;
  KEnvironmentKey(this.name) : _fallback = null;
  KEnvironmentKey.withDefault(this.name, T value) : _fallback = (() => value);

  Widget provide(T value, Widget child) => _Environment(this, value, child);

  T read(BuildContext context) {
    final entry = InheritedModel.inheritFrom<_Environment>(
      context,
      aspect: this,
    );
    if (entry != null && identical(entry.token, this)) return entry.value as T;
    final fallback = _fallback;
    if (fallback != null) return fallback();
    throw FlutterError(
      'No ancestor supplied the kFlutter environment key "$name".',
    );
  }
}

class _Environment extends InheritedModel<Object> {
  final Object token;
  final Object? value;
  const _Environment(this.token, this.value, Widget child)
    : super(child: child);

  @override
  bool isSupportedAspect(Object aspect) => identical(aspect, token);

  @override
  bool updateShouldNotify(_Environment oldWidget) =>
      token != oldWidget.token || value != oldWidget.value;

  @override
  bool updateShouldNotifyDependent(
    _Environment oldWidget,
    Set<Object> dependencies,
  ) => dependencies.contains(token) || dependencies.contains(oldWidget.token);
}

/// Preserve the editing session across parent rebuilds. onChanged only reports
/// user edits, so applying an external value never feeds back into the binding.
class KBoundTextField extends StatefulWidget {
  final String label;
  final String value;
  final ValueChanged<String> onChanged;

  const KBoundTextField({
    super.key,
    required this.label,
    required this.value,
    required this.onChanged,
  });

  @override
  State<KBoundTextField> createState() => _BoundTextFieldState();
}

class _BoundTextFieldState extends State<KBoundTextField> {
  late final _controller = TextEditingController(text: widget.value);

  @override
  void didUpdateWidget(KBoundTextField oldWidget) {
    super.didUpdateWidget(oldWidget);
    final text = widget.value;
    if (_controller.text == text) return;
    final selection = _controller.selection;
    _controller.value = TextEditingValue(
      text: text,
      selection: selection.isValid
          ? selection.copyWith(
              baseOffset: selection.baseOffset.clamp(0, text.length),
              extentOffset: selection.extentOffset.clamp(0, text.length),
            )
          : TextSelection.collapsed(offset: text.length),
    );
  }

  @override
  Widget build(BuildContext context) => TextField(
    controller: _controller,
    decoration: InputDecoration(labelText: widget.label),
    onChanged: widget.onChanged,
  );

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }
}
