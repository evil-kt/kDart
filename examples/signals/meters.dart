import 'package:flutter/foundation.dart';

class GoalStats extends ChangeNotifier {
  int adjustments = 0;

  void adjusted() {
    adjustments++;
    notifyListeners();
  }
}

final stats = GoalStats();
GoalStats goalStats() => stats;

final daily = ValueNotifier<int>(60);
final weekend = ValueNotifier<int>(90);
ValueListenable<int> targetFor(bool alternate) => alternate ? weekend : daily;
void raiseTarget(bool alternate) {
  final chosen = alternate ? weekend : daily;
  chosen.value = chosen.value >= 120 ? 40 : chosen.value + 10;
  stats.adjusted();
}

// The test uses this trace to check setup/cleanup order across a frame.
final events = <String>[];
void record(String event) => events.add(event);
