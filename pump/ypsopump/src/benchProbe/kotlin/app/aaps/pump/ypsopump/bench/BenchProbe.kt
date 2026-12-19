package app.aaps.pump.ypsopump.bench

import app.aaps.pump.ypsopump.protocol.ble.YpsoBleTransport
import kotlinx.coroutines.CancellationException

/**
 * Runs the one step a run names against a bench pump connected to no one. A missing statement, counter or argument
 * is refused before the first byte is sent; a step may still refuse after it has read the pump. Every change a step
 * makes is undone in a path that cancellation and exceptions cannot skip. The report holds no key, address, password
 * or serial.
 */
class BenchProbe(
    private val transport: YpsoBleTransport,
    private val phone: BenchPhone,
    private val sink: (String) -> Unit = {},
    private val sync: () -> Unit = {}
) {

    suspend fun run(raw: Map<String, String>): BenchReport {
        val report = BenchReport(sink, sync)
        val args = BenchArguments(raw)
        report.line("$HEADER; phone Android ${phone.androidVersion}; phone clock ${phone.now()}")
        val step = BenchSteps.all.firstOrNull { it.name == args.step }
        if (step == null) {
            args.step?.let { report.line("no step is called \"$it\"") }
            listSteps(report)
            report.line("nothing was sent")
            return report
        }
        report.line("step ${step.name}: ${step.answers}")
        val session = try {
            prepare(step, args, report)
        } catch (e: ProbeRefusal) {
            report.line("REFUSED: ${e.message}")
            report.line("nothing was sent; no write counter used this run")
            return report
        }
        step.delivers?.let { report.synced("THIS RUN DELIVERS INSULIN: ${it(args)}") }
        if (step.writes) report.line("do not interrupt this run: a step that changes the pump undoes the change before it ends")
        if (step.provokes139) report.line("this step is designed to provoke final-frame status 139 (write counter below the floor)")
        val run = StepRun(session, args)
        try {
            if (session.open()) step.run(run)
            else report.line("the link did not become ready; nothing else was sent")
        } catch (e: LinkDown) {
            report.line("STOPPED: ${e.message}")
        } catch (e: ProbeRefusal) {
            report.line("REFUSED: ${e.message}")
        } catch (e: CancellationException) {
            report.line("STOPPED: the run was cancelled")
            throw e
        } catch (e: Exception) {
            report.line("STOPPED by ${e::class.simpleName}")
        } finally {
            run.restoreAll()
            session.close()
            footer(session, args, report)
            if (step.writes) checklist(run, report)
        }
        return report
    }

    private fun prepare(step: BenchStep, args: BenchArguments, report: BenchReport): BenchSession {
        if (step.writes && !args.benchStatement)
            throw ProbeRefusal("step ${step.name} writes to the pump; state that it is a bench pump connected to no one with -e ${BenchArgumentNames.BENCH} $BENCH_STATEMENT")
        val key = args.key()
        val address = args.address()
        val startCounter = args.startCounter()
        if (step.counter == CounterNeed.REQUIRED && startCounter == null)
            throw ProbeRefusal("step ${step.name} needs -e ${BenchArgumentNames.START_COUNTER}: the last write counter a run printed plus one, or what counter-floor established")
        step.arguments.forEach { args.check(it) }
        step.validate?.invoke(args)
        return BenchSession(transport, key, address, report, phone, step.writesTo, startCounter.takeIf { step.counter != CounterNeed.NONE })
    }

    private fun footer(session: BenchSession, args: BenchArguments, report: BenchReport) {
        report.line("firmware ${session.firmware ?: "not read"}; phone Android ${phone.androidVersion}")
        report.line("counters seen: reboot ${session.reboot ?: "not read"}, read counter first ${session.firstReadCounter ?: "-"} last ${session.lastReadCounter ?: "-"}")
        val last = session.highestWriteCounter
        if (last == null) {
            report.line("no write counter used this run${args.startCounter()?.let { "; next run can still use -e ${BenchArgumentNames.START_COUNTER} $it" } ?: ""}")
            return
        }
        val advice = session.nextRunAdvice
            ?: if (session.highestAccepted) "next run: -e ${BenchArgumentNames.START_COUNTER} ${last + 1}"
            else "that write is not known to be accepted, so the floor may be at or above it; next run: counter-floor -e ${BenchArgumentNames.START_COUNTER} ${last + 1}"
        report.line("LAST WRITE COUNTER USED: $last; $advice")
    }

    private fun checklist(run: StepRun, report: BenchReport) {
        report.line("OPERATOR CHECKLIST: confirm on the pump's screen, and write down what it shows:")
        run.checklist.ifEmpty { listOf("nothing to confirm: this step moved only a history or setting selector, which the pump's screen does not show") }
            .forEach { report.line("  [ ] $it") }
    }

    private fun listSteps(report: BenchReport) {
        report.line("steps (one per run, -e ${BenchArgumentNames.STEP} <name>):")
        BenchSteps.all.forEach { step ->
            val needs = buildList {
                if (step.writes) add("-e ${BenchArgumentNames.BENCH} $BENCH_STATEMENT")
                if (step.counter == CounterNeed.REQUIRED) add("-e ${BenchArgumentNames.START_COUNTER} <n>")
                step.arguments.forEach { add("-e ${it.name} <${if (it.required) "required" else "optional"}>") }
            }
            report.line("  ${step.name}: ${step.answers}${if (needs.isEmpty()) "" else "; needs ${needs.joinToString(" ")}"}")
        }
        report.line("every step needs -e ${BenchArgumentNames.KEY} <64 hex> -e ${BenchArgumentNames.ADDRESS} <AA:BB:CC:DD:EE:FF>")
        BenchSteps.notCovered.forEach { report.line("not covered: $it") }
    }

    companion object {

        const val HEADER = "YpsoPump bench probe"
    }
}
