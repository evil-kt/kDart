import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:kflutter_dynamic/kflutter.dart'
    show KDynamic, KSignals, KAuto, KPart, KLocal;
import 'package:kflutter_dynamic/kotlin.g.dart' as kt;
import 'package:kflutter_dynamic/trace.dart';

class _Meter extends ValueNotifier<int> {
  _Meter(super.value);
  bool get subscribed => hasListeners;
}

void main() {
  setUp(() {
    builds.clear();
    evaluations.clear();
    lastRead.clear();
    events.clear();
  });

  Future<void> mount(WidgetTester tester, Widget app) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(390, 850);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    await tester.pumpWidget(app);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  }

  Future<void> press(WidgetTester tester, Finder control) async {
    await tester.ensureVisible(control);
    await tester.tap(control);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  }

  testWidgets(
    'captures run in order, share one local, and keep effect-only reads out',
    (tester) async {
      final signals = KSignals(() => fail('owner should not rebuild'));
      final count = signals.cell(1);
      final log = <String>[];
      Widget text(String value) {
        log.add(value);
        return Text(value);
      }

      final content = signals.build(null, () {
        final total = KLocal(() {
          log.add('local');
          return count.value * 10;
        });
        return Column(
          children: [
            text('before'),
            KAuto.node(() => text('one ${total.value}')),
            KAuto.node(() => text('two ${total.value}')),
            text('after'),
          ],
        );
      });
      expect(log, ['local', 'before', 'one 10', 'two 10', 'after']);
      await mount(
        tester,
        Directionality(textDirection: TextDirection.ltr, child: content),
      );
      expect(log.length, 5);
      count.value = 2;
      await tester.pump();
      expect(log.skip(5), ['local', 'one 20', 'two 20']);
      await tester.pumpWidget(const SizedBox());
      signals.dispose();
    },
  );

  testWidgets(
    'conditional groups preserve direct children, spacing and static widget identities',
    (tester) async {
      final scope = KSignals(() => fail('no owner rebuild'));
      final level = scope.cell(0);
      var branches = 0;
      var layouts = 0;
      final fixed = Text('right');
      final row = KAuto.layout(
        [
          KPart.child(const Text('left')),
          KPart.branch(() => level.value > 0, (visible) {
            branches++;
            return visible
                ? [const Expanded(child: Text('wide')), const Spacer()]
                : [];
          }),
          KPart.child(fixed),
        ],
        (children) {
          layouts++;
          return Row(spacing: 12, children: children);
        },
      );
      await mount(
        tester,
        Directionality(textDirection: TextDirection.ltr, child: row),
      );
      Row current() => tester.widget<Row>(find.byType(Row));
      expect(current().children.length, 2);
      level.value = 1;
      await tester.pump();
      final full = current();
      expect(full.children.length, 4);
      expect(full.children[1], isA<Expanded>());
      expect(full.children.last, same(fixed));
      level.value = 2;
      await tester.pump();
      expect(current(), same(full));
      expect([branches, layouts], [2, 2]);
      level.value = 0;
      await tester.pump();
      expect(current().children.length, 2);
      expect(current().children.last, same(fixed));
      expect([branches, layouts], [3, 3]);
      await tester.pumpWidget(const SizedBox());
      scope.dispose();
    },
  );

  testWidgets('an inactive branch and a sibling never rerun the page', (
    tester,
  ) async {
    await mount(tester, kt.App());
    final heading = tester.widget<Text>(find.text('Local updates'));
    final original = Map.of(builds);
    expect(evaluations, ['page', 'mint', 'iris', 'linked', 'threshold']);
    final irisCard = tester.widget(find.byKey(const ValueKey('iris')));
    final irisTitle = tester.widget<Text>(find.text('Iris'));
    final add = find.descendant(
      of: find.byKey(const ValueKey('irisPlus')),
      matching: find.byType(FilledButton),
    );
    final irisButton = tester.widget<FilledButton>(add);
    final numeric = tester.widget<Text>(find.text('5'));
    expect(original, {
      'page': 1,
      'mint': 1,
      'iris': 1,
      'linked': 1,
      'threshold': 1,
    });
    expect(events, ['follow mint']);
    await press(tester, find.byKey(const ValueKey('irisPlus')));
    expect(builds, {...original, 'iris': 2});
    expect(tester.widget(find.byKey(const ValueKey('iris'))), same(irisCard));
    expect(tester.widget<Text>(find.text('Iris')), same(irisTitle));
    expect(tester.widget<FilledButton>(add), same(irisButton));
    expect(tester.widget<Text>(find.text('6')), isNot(same(numeric)));
    expect(lastRead, {'mint': 2, 'iris': 6, 'linked': 2});
    expect(find.text('Mint  /  2'), findsOneWidget);
    await press(tester, find.text('Follow Iris'));
    expect(builds, {...original, 'iris': 2, 'linked': 2});
    expect(find.text('Iris  /  6'), findsOneWidget);
    expect(events, ['follow mint', 'leave mint', 'follow iris']);
    await press(tester, find.byKey(const ValueKey('mintPlus')));
    expect(builds, {...original, 'iris': 2, 'mint': 2, 'linked': 2});
    expect(events.last, 'mint 2 to 3');
    await press(tester, find.byKey(const ValueKey('irisPlus')));
    expect(builds, {...original, 'iris': 3, 'mint': 2, 'linked': 3});
    expect(find.text('Iris  /  7'), findsOneWidget);
    expect(lastRead, {'mint': 3, 'iris': 7, 'linked': 7});
    expect(tester.widget<Text>(find.text('Local updates')), same(heading));
    await tester.pumpWidget(const SizedBox());
    expect(events.last, 'leave iris');
  });

  testWidgets(
    'coalesces writes and skips equal derived values and reverted writes',
    (tester) async {
      final model = kt.Counters();
      await mount(tester, MaterialApp(home: Scaffold(body: kt.Board(model))));
      final before = tester.widget<Text>(find.textContaining('Mint below'));
      model.mint = 3;
      model.mint = 4;
      model.iris = 12;
      model.iris = 5;
      await tester.pumpAndSettle();
      expect(builds, {
        'page': 1,
        'mint': 2,
        'iris': 1,
        'linked': 2,
        'threshold': 1,
      });
      expect(events, ['follow mint', 'mint 2 to 4']);
      expect(
        tester.widget<Text>(find.textContaining('Mint below')),
        same(before),
      );
      model.mint = 5;
      await tester.pumpAndSettle();
      final after = tester.widget<Text>(find.textContaining('Mint reached'));
      expect(after.style!.color, const Color(0xff11624c));
      expect(before.style!.color, const Color(0xff835d26));
      expect(builds, {
        'page': 1,
        'mint': 3,
        'iris': 1,
        'linked': 3,
        'threshold': 2,
      });
      await press(tester, find.byKey(const ValueKey('reset')));
      expect(builds, {
        'page': 1,
        'mint': 4,
        'iris': 1,
        'linked': 4,
        'threshold': 3,
      });
      await tester.pumpWidget(const SizedBox());
      final count = events.length;
      model.mint = 77;
      await tester.pump();
      expect(events.length, count);
      model.dispose();
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'nested readers subscribe independently and detach when a branch disappears',
    (tester) async {
      final signals = KSignals(() => fail('parent rebuilt'));
      final shown = signals.cell(true);
      final inner = signals.cell(1);
      var outerBuilds = 0;
      var innerBuilds = 0;
      await mount(
        tester,
        Directionality(
          textDirection: TextDirection.ltr,
          child: signals.build(
            null,
            () => KDynamic(
              builder: (_) {
                outerBuilds++;
                if (!shown.value) return const SizedBox();
                return KDynamic(
                  builder: (_) {
                    innerBuilds++;
                    return Text('nested ${inner.value}');
                  },
                );
              },
            ),
          ),
        ),
      );
      inner.value++;
      await tester.pump();
      expect(find.text('nested 2'), findsOneWidget);
      expect([outerBuilds, innerBuilds], [1, 2]);
      shown.value = false;
      await tester.pump();
      inner.value++;
      expect(tester.binding.hasScheduledFrame, isFalse);
      await tester.pump();
      expect([outerBuilds, innerBuilds], [2, 2]);
      shown.value = true;
      await tester.pump();
      expect(find.text('nested 3'), findsOneWidget);
      expect([outerBuilds, innerBuilds], [3, 3]);
      await tester.pumpWidget(const SizedBox());
      inner.value++;
      expect(tester.binding.hasScheduledFrame, isFalse);
      signals.dispose();
    },
  );

  testWidgets(
    'native selectors and callback-only reads stay outside the parent build',
    (tester) async {
      final a = _Meter(100);
      final b = _Meter(200);
      final scope = KSignals(() => fail('owner should not rebuild'));
      final alternate = scope.cell(false);
      final source = scope.select(() => alternate.value ? b : a);
      expect(a.subscribed, isFalse);
      final other = scope.cell(0);
      var renders = 0;
      var clicked = 0;
      scope.watch(() => other.value, (n, old) => events.add('watch $old $n'));
      scope.effect(null, (life) {
        final v = other.value;
        events.add('effect $v');
        life.onDispose(() => events.add('stop $v'));
      });
      await mount(
        tester,
        Directionality(
          textDirection: TextDirection.ltr,
          child: scope.build(
            null,
            () => KDynamic(
              builder: (_) {
                renders++;
                return GestureDetector(
                  onTap: () => clicked = other.value,
                  child: Text('source ${source.current.value}'),
                );
              },
            ),
          ),
        ),
      );
      expect(a.subscribed, isTrue);
      other.value = 4;
      await tester.pumpAndSettle();
      expect(events, ['effect 0', 'watch 0 4', 'stop 0', 'effect 4']);
      await tester.tap(find.text('source 100'));
      expect(clicked, 4);
      expect(renders, 1);
      alternate.value = true;
      await tester.pump();
      expect(find.text('source 200'), findsOneWidget);
      expect(a.subscribed, isFalse);
      expect(b.subscribed, isTrue);
      a.value++;
      expect(tester.binding.hasScheduledFrame, isFalse);
      b.value++;
      await tester.pump();
      expect(renders, 3);
      expect(find.text('source 201'), findsOneWidget);
      await tester.pumpWidget(const SizedBox());
      expect(b.subscribed, isFalse);
      scope.dispose();
      expect(events.last, 'stop 4');
      a.dispose();
      b.dispose();
    },
  );

  testWidgets(
    'parent configuration and inherited data override cached children',
    (tester) async {
      Widget panel(String prefix, TextDirection direction) => Directionality(
        textDirection: direction,
        child: KDynamic(
          builder: (ctx) => Text('$prefix / ${Directionality.of(ctx).name}'),
        ),
      );
      await tester.pumpWidget(panel('before', TextDirection.ltr));
      expect(find.text('before / ltr'), findsOneWidget);
      await tester.pumpWidget(panel('after', TextDirection.ltr));
      expect(find.text('after / ltr'), findsOneWidget);
      await tester.pumpWidget(panel('after', TextDirection.rtl));
      expect(find.text('after / rtl'), findsOneWidget);
    },
  );
}
