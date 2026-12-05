import 'dart:io';

import 'package:flutter_test/flutter_test.dart';

void main() {
  final framework = Directory('ios/frameworks/ZGMatter.framework');

  test('vendored ZGMatter framework exists and contains its executable', () {
    expect(framework.existsSync(), isTrue);
    final executable = File('${framework.path}/ZGMatter');
    expect(executable.existsSync(), isTrue);
    expect(executable.lengthSync(), greaterThan(0));
  });

  test('vendored ZGMatter framework contains no TAPI .tbd stubs', () {
    expect(framework.existsSync(), isTrue);
    final linkerStubs = framework
        .listSync(recursive: true)
        .whereType<File>()
        .map((file) => file.path)
        .where((path) => path.endsWith('.tbd'))
        .toList();

    expect(
      linkerStubs,
      isEmpty,
      reason: 'A .tbd file inside a framework triggers App Store ITMS-90565. ',
    );
  });
}
