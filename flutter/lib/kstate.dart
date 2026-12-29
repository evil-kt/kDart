import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';

/// A synchronous read collects only the Listenables reached on this execution.
/// A nested computed owns its own reads. The caller depends on the computed.
class _Reads {
  static Map<Listenable, Object?>? _current;
  static void record(Listenable source, Object? value) {
    _current?[source] = value;
  }

  final VoidCallback invalidate;
  Map<Listenable, Object?> _sources = Map.identity();
  _Reads(this.invalidate);

  // Capturing a render value is synchronous and does not install listeners.
  // A mounted KDynamic takes ownership of the subscriptions in collect().
  static _Snapshot<T> capture<T>(T Function() read) {
    final previous = _current;
    final next = Map<Listenable, Object?>.identity();
    _current = next;
    try {
      return _Snapshot(read(), next);
    } finally {
      _current = previous;
    }
  }

  T collect<T>(T Function() read) {
    final result = capture(read);
    final next = result.inputs;
    for (final item in _sources.keys) {
      if (!next.containsKey(item)) item.removeListener(invalidate);
    }
    for (final item in next.keys) {
      if (!_sources.containsKey(item)) item.addListener(invalidate);
    }
    _sources = next;
    return result.value;
  }

  // A computed may have invalidated without changing its result. Compare at
  // frame time so a burst of writes never forces intermediate computations.
  bool get changed => differs(_sources);

  static bool differs(Map<Listenable, Object?> inputs) {
    for (final entry in inputs.entries) {
      final source = entry.key;
      if (source is KSource) {
        if (source._revision != entry.value) return true;
      } else if (source is! ValueListenable || source.value != entry.value) {
        return true;
      }
    }
    return false;
  }

  void dispose() {
    for (final source in _sources.keys) {
      source.removeListener(invalidate);
    }
    _sources.clear();
  }
}

class _Snapshot<T> {
  final T value;
  final Map<Listenable, Object?> inputs;
  _Snapshot(this.value, this.inputs);
}

/// Compiler-generated local expressions keep their first evaluation in source
/// order. Multiple users share the value but subscribe independently.
class KLocal<T> {
  final T Function() _read;
  _Snapshot<T> _last;
  KLocal(this._read) : _last = _Reads.capture(_read);

  T get value {
    if (_Reads.differs(_last.inputs)) _last = _Reads.capture(_read);
    _Reads._current?.addAll(_last.inputs);
    return _last.value;
  }
}

/// One entry in a Row, Column or Stack can produce zero or more direct children.
/// Keep the original child list while the predicate has the same result.
class KPart {
  final List<Widget> Function() _read;
  KPart._(this._read);

  factory KPart.child(Widget child) {
    final children = [child];
    return KPart._(() => children);
  }

  factory KPart.group(List<Widget> Function() create) {
    final local = KLocal(create);
    return KPart._(() => local.value);
  }

  factory KPart.branch(
    bool Function() test,
    List<Widget> Function(bool) create,
  ) {
    final condition = KLocal(test);
    var active = condition._last.value;
    var body = KLocal(() => create(active));
    return KPart._(() {
      final next = condition.value;
      if (active != next) {
        active = next;
        body = KLocal(() => create(active));
      }
      return body.value;
    });
  }
}

/// Generated code isolates reads at the closest node. Static paths have no
/// additional element. The initial render is reused on mount.
abstract final class KAuto {
  static Widget node(Widget Function() create) {
    final local = KLocal(create);
    if (local._last.inputs.isEmpty) return local._last.value;
    return KDynamic(builder: (_) => local.value);
  }

  static Widget decorate(Widget child, Widget Function(Widget) wrap) =>
      node(() => wrap(child));

  static Widget layout(
    List<KPart> parts,
    Widget Function(List<Widget>) create,
  ) {
    List<Widget>? previous;
    KLocal<Widget>? cached;
    return node(() {
      final children = [for (final part in parts) ...part._read()];
      if (!listEquals(previous, children)) {
        previous = children;
        cached = KLocal(() => create(children));
      }
      return cached!.value;
    });
  }
}

/// Flutter owns the element, identity and frame scheduling. Only this
/// builder's synchronous reads subscribe this particular mounted instance.
class KDynamic extends StatefulWidget {
  final WidgetBuilder builder;
  const KDynamic({super.key, required this.builder});

  @override
  State<KDynamic> createState() => _KDynamicState();
}

class _KDynamicState extends State<KDynamic> {
  late final _reads = _Reads(_invalidate);
  Widget? _child;
  bool _pending = false;

  void _invalidate() {
    if (!mounted || _pending) return;
    setState(() => _pending = true);
  }

  @override
  void didUpdateWidget(KDynamic oldWidget) {
    super.didUpdateWidget(oldWidget);
    // A new closure can capture non-reactive values from the parent.
    _child = null;
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _child = null;
  }

  @override
  Widget build(BuildContext context) {
    _pending = false;
    final previous = _child;
    if (previous != null && !_reads.changed) return previous;
    final next = _reads.collect(() => widget.builder(context));
    _child = next;
    return next;
  }

  @override
  void dispose() {
    _reads.dispose();
    super.dispose();
  }
}

/// Invalidate derived data before notifying anyone observing the whole model.
class KValue<T> extends ValueNotifier<T> {
  final VoidCallback? _publish;
  KValue(super.value, this._publish);

  @override
  T get value {
    final current = super.value;
    _Reads.record(this, current);
    return current;
  }

  @override
  set value(T next) {
    if (super.value == next) return;
    super.value = next;
    _publish?.call();
  }
}

/// Lazy invalidation. Equality checks for user callbacks happen in watch.
class KComputed<T> extends ChangeNotifier implements ValueListenable<T> {
  final T Function() _read;
  late final _reads = _Reads(invalidate);
  late T _cached;
  bool _dirty = true;
  bool _computing = false;

  KComputed(this._read);

  @override
  T get value {
    if (_computing) throw StateError('Circular computed dependency');
    if (_dirty) {
      _computing = true;
      try {
        _cached = _reads.collect(_read);
        _dirty = false;
      } finally {
        _computing = false;
      }
    }
    _Reads.record(this, _cached);
    return _cached;
  }

  void invalidate() {
    if (_dirty) return;
    _dirty = true;
    notifyListeners();
  }

  @override
  void dispose() {
    _reads.dispose();
    super.dispose();
  }
}

/// A stable dependency even if the parent replaces the native notifier.
class KSource<T extends Listenable> extends ChangeNotifier {
  late T _source;
  final T Function()? _select;
  late final _selection = _Reads(refresh);
  int _revision = 0;

  KSource(this._source) : _select = null;

  KSource.select(T Function() select) : _select = select {
    _source = _selection.collect(select);
  }

  // Observe a native source only while it has consumers. Generated models
  // expose their fields separately, so only replacement matters here.
  void _attach() {
    if (_source is! KObservable) _source.addListener(_notified);
  }

  void _detach() {
    if (_source is! KObservable) _source.removeListener(_notified);
  }

  @override
  void addListener(VoidCallback listener) {
    final first = !hasListeners;
    super.addListener(listener);
    if (first) _attach();
  }

  @override
  void removeListener(VoidCallback listener) {
    final attached = hasListeners;
    super.removeListener(listener);
    if (attached && !hasListeners) _detach();
  }

  T get current {
    _Reads.record(this, _revision);
    return _source;
  }

  void refresh() {
    final select = _select;
    if (select != null) replace(_selection.collect(select));
  }

  void replace(T next) {
    if (identical(next, _source)) return;
    if (hasListeners) _detach();
    _source = next;
    if (hasListeners) _attach();
    _notified();
  }

  void _notified() {
    _revision++;
    notifyListeners();
  }

  @override
  void dispose() {
    if (_select != null) _selection.dispose();
    if (hasListeners) _detach();
    super.dispose();
  }
}

/// A model is an ordinary Flutter ChangeNotifier, usable by ListenableBuilder.
abstract class KObservable extends ChangeNotifier {
  @protected
  late final kSignals = KSignals.model(notifyListeners);

  @override
  void dispose() {
    kSignals.dispose();
    super.dispose();
  }
}

class KEffectScope {
  final List<VoidCallback> _cleanups = [];
  void onDispose(VoidCallback action) => _cleanups.add(action);

  void _close() {
    for (final action in _cleanups.reversed) {
      _guard(action);
    }
    _cleanups.clear();
  }
}

void _guard(VoidCallback action) {
  try {
    action();
  } catch (error, stack) {
    FlutterError.reportError(
      FlutterErrorDetails(exception: error, stack: stack, library: 'kFlutter'),
    );
  }
}

abstract class _Reaction {
  void sample();
  void flush();
  void dispose() {}
}

/// Compare the last delivered value with the last completed build. A -> B -> A
/// before a frame has no visible change. Callbacks run outside the build phase.
class _Watch<T> extends _Reaction {
  final T Function() read;
  final void Function(T, T) callback;
  bool immediate;
  late T _old;
  late T _current;
  bool _first = true;
  bool _pending = false;

  final _Reads _reads;

  _Watch(this.read, this.callback, this.immediate, VoidCallback changed)
    : _reads = _Reads(changed);

  @override
  void dispose() => _reads.dispose();

  @override
  void sample() {
    _current = _reads.collect(read);
    if (_first) {
      _old = _current;
      _first = false;
      _pending = immediate;
    } else {
      _pending = immediate || _old != _current;
    }
  }

  @override
  void flush() {
    if (!_pending) return;
    _pending = false;
    final old = immediate ? _current : _old;
    immediate = false;
    _old = _current;
    callback(_current, old);
  }
}

class _Effect extends _Reaction {
  final Object? Function()? key;
  final void Function(KEffectScope) run;
  final VoidCallback schedule;
  late final _reads = _Reads(key == null ? invalidate : schedule);
  KEffectScope? _active;
  Object? _previous;
  Object? _current;
  bool _dirty = true;

  _Effect(this.key, this.run, this.schedule);

  void invalidate() {
    if (_dirty || key != null) return;
    _dirty = true;
    schedule();
  }

  @override
  void sample() {
    if (key != null) {
      _current = _reads.collect(key!);
      _dirty = _active == null || _previous != _current;
    }
  }

  @override
  void flush() {
    if (!_dirty) return;
    _dirty = false;
    _previous = _current;
    _active?._close();
    final next = _active = KEffectScope();
    if (key == null) {
      _reads.collect(() => run(next));
    } else {
      run(next);
    }
  }

  @override
  void dispose() {
    _reads.dispose();
    _active?._close();
    _active = null;
  }
}

/// One owner per mounted State or Observable. Flutter schedules builds, and a
/// single post-frame callback delivers all effects for a completed build.
class KSignals {
  final VoidCallback? _publish;
  final VoidCallback? _rebuild;
  final List<VoidCallback> _release = [];
  final List<VoidCallback> _invalidate = [];
  final List<_Reaction> _reactions = [];
  bool _disposed = false;
  bool _scheduled = false;
  bool _building = false;
  bool _hasBuilt = false;
  bool _pendingBuild = false;
  late final _render = _Reads(_notify);

  bool _samplePending = false;
  KSignals(VoidCallback rebuild) : _rebuild = rebuild, _publish = null;
  KSignals.model(VoidCallback publish) : _publish = publish, _rebuild = null;

  bool get disposed => _disposed;

  KValue<T> cell<T>(T initial) {
    final cell = KValue<T>(initial, _publish);
    _release.add(cell.dispose);
    return cell;
  }

  KComputed<T> computed<T>(T Function() read) {
    final value = KComputed<T>(read);
    _invalidate.add(value.invalidate);
    _release.add(value.dispose);
    return value;
  }

  KSource<T> observe<T extends Listenable>(T source) {
    final subscription = KSource<T>(source);
    _release.add(subscription.dispose);
    return subscription;
  }

  KSource<T> select<T extends Listenable>(T Function() read) {
    final subscription = KSource<T>.select(read);
    _release.add(subscription.dispose);
    return subscription;
  }

  KSource<T> own<T extends ChangeNotifier>(T Function() create) {
    final source = create();
    _release.add(source.dispose);
    return observe(source);
  }

  void watch<T>(
    T Function() read,
    void Function(T, T) callback, {
    bool immediate = false,
  }) {
    _reactions.add(_Watch<T>(read, callback, immediate, _scheduleReaction));
  }

  void effect(Object? Function()? key, void Function(KEffectScope) body) {
    final effect = _Effect(key, body, _scheduleReaction);
    _reactions.add(effect);
    if (key == null) _invalidate.add(effect.invalidate);
  }

  void _notify() {
    if (_disposed || _building || _pendingBuild) return;
    _pendingBuild = true;
    _rebuild?.call();
  }

  // watch and effect must continue to run even when no widget reads their
  // sources. Schedule a frame, never a rebuild of the owning View.
  void _scheduleReaction() {
    _samplePending = true;
    if (!_building && _hasBuilt) _queueFlush();
  }

  void _sample() {
    _samplePending = false;
    for (final reaction in _reactions) {
      reaction.sample();
    }
  }

  void _queueFlush() {
    if (_disposed || _scheduled || _reactions.isEmpty) return;
    _scheduled = true;
    final binding = WidgetsBinding.instance;
    binding.addPostFrameCallback((_) {
      _scheduled = false;
      if (_disposed) return;
      if (_samplePending) _sample();
      for (final reaction in _reactions) {
        _guard(reaction.flush);
      }
    });
    binding.ensureVisualUpdate();
  }

  // Native configuration and InheritedWidget reads have no separate Listenable.
  void inputsChanged() {
    _building = true;
    try {
      for (final invalidate in _invalidate) {
        invalidate();
      }
    } finally {
      _building = false;
    }
  }

  Widget build(VoidCallback? update, Widget Function() render) {
    _building = true;
    try {
      _pendingBuild = false;
      if (_hasBuilt) update?.call();
      _hasBuilt = true;
      _sample();
      final result = _render.collect(render);
      _queueFlush();
      return result;
    } finally {
      _building = false;
    }
  }

  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _render.dispose();
    for (final reaction in _reactions.reversed) {
      reaction.dispose();
    }
    for (final release in _release.reversed) {
      release();
    }
    _reactions.clear();
    _release.clear();
    _invalidate.clear();
  }
}
