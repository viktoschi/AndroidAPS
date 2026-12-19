# Overview screen

- **Design before code.** Audit upstream's overview in `ui/src/commonMain/kotlin/app/aaps/ui/compose/overview`,
  decide what the screen must answer at a glance, then choose a layout. Code starts when the maintainer has agreed
  to the design.
- **Minimal,** with therapy state, dose units and consequential actions unambiguous.
- **Its own module,** selected at one point in upstream's navigation. Upstream's overview code stays intact.
- **Reach is undecided.** Ask the maintainer before redesigning a dosing or action screen the overview opens.
