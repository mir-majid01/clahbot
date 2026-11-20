AutoClash read-only diagnostic capture
session: diag-20261117-134709-946
started: 1794903429968
captures: 3 (3 usable, 0 failed)
images: enabled

No gesture was dispatched by this capture. The screen was only read.
Pull with:
  adb exec-out run-as com.clahbot tar -cf - files/diag/diag-20261117-134709-946 > diag-diag-20261117-134709-946.tar
or per file:
  adb exec-out run-as com.clahbot cat files/diag/diag-20261117-134709-946/manifest.json

manifest.json holds: coordinate spaces, OCR lines with boxes,
every fraction candidate, builder-face scores, the screen-state
classification with its visible anchors, and the list-panel geometry.
