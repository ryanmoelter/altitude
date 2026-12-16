package com.ryanmoelter.altitude.trace

import com.ryanmoelter.altitude.facts.ArgFact
import com.ryanmoelter.altitude.facts.CallFact
import com.ryanmoelter.altitude.facts.DeclFact
import com.ryanmoelter.altitude.facts.Derived
import com.ryanmoelter.altitude.facts.Facts
import com.ryanmoelter.altitude.facts.FileFact
import com.ryanmoelter.altitude.facts.FlowFact
import com.ryanmoelter.altitude.facts.NodeFact
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val FILE = "src/App.kt"

/**
 * Two fixtures. In the first, `main` passes a root value to `f` from two calls, and each call's
 * result reaches its own terminal, so `f`'s parameter sits on both paths under different calls: a
 * merge. In the second, a root value is built into an object with a sibling, and three properties
 * are read back: `a` as built, `b` (a field mismatch) and `c`, which reaches no terminal.
 */
class BranchesTest {
  private val main = DeclFact("fun:app/main()", "fun", "main", "file:$FILE", FILE, "1:1-20:1")
  private val f = DeclFact("fun:app/f()", "fun", "f", "file:$FILE", FILE, "30:1-40:1")
  private val param = DeclFact("fun:app/f()#p", "param", "p", f.sym, FILE, "30:7-30:8", index = 0)
  private val ret = "${f.sym}#<ret>"

  private fun at(line: Int, kind: String) = "$FILE:$line:1-$line:9:$kind"

  private fun node(line: Int, kind: String, scope: DeclFact = main, target: String? = null) = NodeFact(at(line, kind), kind, scope.sym, target = target)

  private fun flow(from: String, to: String, kind: String = "assign", at: String = from) = FlowFact(from, to, kind, at)

  private val root = node(1, "localRef")
  private val arg1 = node(10, "localRef")
  private val arg2 = node(11, "localRef")
  private val call1 = CallFact(at(10, "call"), main.sym, f.sym, "static", targetInSource = true, result = at(10, "callResult"))
  private val call2 = CallFact(at(11, "call"), main.sym, f.sym, "static", targetInSource = true, result = at(11, "callResult"))
  private val inF = node(31, "paramRef", f, target = param.sym)
  private val end1 = node(12, "localRef")
  private val end2 = node(13, "localRef")

  private val callsProgram =
    Program(
      Facts(
        files = listOf(FileFact(FILE, ":", generated = false)),
        decls = listOf(main, f, param),
        nodes = listOf(root, arg1, arg2, inF, end1, end2, NodeFact(call1.result!!, "callResult", main.sym, target = call1.id), NodeFact(call2.result!!, "callResult", main.sym, target = call2.id)),
        calls = listOf(call1, call2),
        args = listOf(ArgFact(call1.id, param.sym, 0, arg1.id, "positional"), ArgFact(call2.id, param.sym, 0, arg2.id, "positional")),
        flows =
          listOf(
            flow(root.id, arg1.id),
            flow(root.id, arg2.id),
            flow(arg1.id, param.sym, "arg", call1.id),
            flow(arg2.id, param.sym, "arg", call2.id),
            flow(param.sym, inF.id, "read"),
            flow(inF.id, ret, "return"),
            flow(ret, call1.result, "return", call1.id),
            flow(ret, call2.result, "return", call2.id),
            flow(call1.result, end1.id),
            flow(call2.result, end2.id),
          ),
      ),
      Derived(),
    )

  private val callsTerminals = Terminals { mapOf(end1.id to TerminalKey("sink", 1), end2.id to TerminalKey("sink", 2))[it] }

  private val propA = DeclFact("prop:app/Box.a", "prop", "a", "class:app/Box", FILE, "50:1-50:9")
  private val propB = DeclFact("prop:app/Box.b", "prop", "b", "class:app/Box", FILE, "51:1-51:9")
  private val propC = DeclFact("prop:app/Box.c", "prop", "c", "class:app/Box", FILE, "52:1-52:9")
  private val built = node(2, "localRef")
  private val sibling = node(3, "localRef")
  private val box = CallFact(at(4, "call"), main.sym, "ctor:app/Box()", "static", targetInSource = true, result = at(4, "callResult"))
  private val readA = node(5, "propRef", target = propA.sym)
  private val readB = node(6, "propRef", target = propB.sym)
  private val readC = node(7, "propRef", target = propC.sym)
  private val gotA = node(8, "localRef")
  private val gotB = node(9, "localRef")

  private val boxProgram =
    Program(
      Facts(
        files = listOf(FileFact(FILE, ":", generated = false)),
        decls = listOf(main, propA, propB, propC),
        nodes = listOf(built, sibling, readA, readB, readC, gotA, gotB, NodeFact(box.result!!, "callResult", main.sym, target = box.id)),
        calls = listOf(box),
        args = listOf(ArgFact(box.id, "ctor:app/Box()#a", 0, built.id, "positional"), ArgFact(box.id, "ctor:app/Box()#b", 1, sibling.id, "positional")),
        flows =
          listOf(
            flow(built.id, box.result, "partOf", box.id),
            flow(sibling.id, box.result, "partOf", box.id),
            flow(box.result, readA.id, "memberOf", readA.id),
            flow(box.result, readB.id, "memberOf", readB.id),
            flow(box.result, readC.id, "memberOf", readC.id),
            flow(readA.id, gotA.id),
            flow(readB.id, gotB.id),
          ),
      ),
      Derived(),
    )

  private val boxTerminals = Terminals { mapOf(gotA.id to TerminalKey("ui", 1), gotB.id to TerminalKey("ui", 2), sibling.id to TerminalKey("entry", 3))[it] }

  private fun tree(program: Program, direction: Direction, root: Set<String>, terminals: Terminals, stops: Set<String> = emptySet()): BranchTree {
    val result = BranchSearch(program).search(direction, root, terminals, BranchOptions(stops))
    return BranchTree(direction, root, stops, result.truncated, result.paths, program)
  }

  private val start = node(1, "localRef")
  private val stop = node(2, "localRef")
  private val detour = (3..5).map { node(it, "localRef") }
  private val goal = node(6, "localRef")

  /** `start → stop → goal` is the cheapest path to `goal`, and `stop` is a stop; three hops more avoid it. */
  private val stopProgram =
    Program(
      Facts(
        files = listOf(FileFact(FILE, ":", generated = false)),
        decls = listOf(main),
        nodes = listOf(start, stop, goal) + detour,
        flows = listOf(flow(start.id, stop.id), flow(stop.id, goal.id)) + (listOf(start) + detour + goal).zipWithNext { a, b -> flow(a.id, b.id) },
      ),
      Derived(),
    )

  private val stopTerminals = Terminals { mapOf(stop.id to TerminalKey("cellWrite", 0), goal.id to TerminalKey("ui", 1))[it] }

  private val cellSlot = "${box.result}#<elem>"
  private val readCell = node(14, "callResult")

  /** The Box built with `a` is written into a cell, read back out of it, and its `b` read. */
  private val cellProgram =
    Program(
      Facts(
        files = listOf(FileFact(FILE, ":", generated = false)),
        decls = listOf(main, propA, propB),
        nodes = listOf(built, readB, gotB, readCell, NodeFact(box.result!!, "callResult", main.sym, target = box.id)),
        calls = listOf(box),
        args = listOf(ArgFact(box.id, "ctor:app/Box()#a", 0, built.id, "positional")),
        flows =
          listOf(
            flow(built.id, box.result, "partOf", box.id),
            flow(box.result, cellSlot),
            flow(cellSlot, readCell.id),
            flow(readCell.id, readB.id, "memberOf", readB.id),
            flow(readB.id, gotB.id),
          ),
      ),
      Derived(cells = listOf(com.ryanmoelter.altitude.facts.CellFact(box.result, mechanism = "MutableStateFlow"))),
    )

  private val cellTerminals = Terminals { mapOf(cellSlot to TerminalKey("cellWrite", 0), gotB.id to TerminalKey("ui", 2))[it] }

  private val log = DeclFact("fun:app/log()", "fun", "log", "file:$FILE", FILE, "30:1-40:1")
  private val props = DeclFact("fun:app/log()#props", "param", "props", log.sym, FILE, "30:7-30:8", index = 0)
  private val value1 = node(1, "localRef")
  private val value2 = node(2, "localRef")
  private val map1 = node(3, "callResult")
  private val map2 = node(4, "callResult")
  private val logCall1 = CallFact(at(5, "call"), main.sym, log.sym, "static", targetInSource = true)
  private val logCall2 = CallFact(at(6, "call"), main.sym, log.sym, "static", targetInSource = true)
  private val inLog = node(31, "paramRef", log, target = props.sym)
  private val forEach = at(32, "call")
  private val each = node(32, "paramRef", log)
  private val logged = node(33, "localRef", log)
  private val onlyIn2 = node(34, "localRef", log)

  /**
   * Two callers each put their own value into their own map and pass it to a shared `log`, which
   * steps into the contents of whichever map it was given. `onlyIn2` is reached from the second
   * map's contents alone, at the same call, so nothing but the container tells the callers apart.
   */
  private val logProgram =
    Program(
      Facts(
        files = listOf(FileFact(FILE, ":", generated = false)),
        decls = listOf(main, log, props),
        nodes = listOf(value1, value2, map1, map2, inLog, each, logged, onlyIn2),
        calls = listOf(logCall1, logCall2),
        args = listOf(ArgFact(logCall1.id, props.sym, 0, map1.id, "positional"), ArgFact(logCall2.id, props.sym, 0, map2.id, "positional")),
        flows =
          listOf(
            flow(value1.id, "${map1.id}#<elem>", at = map1.id),
            flow(value2.id, "${map2.id}#<elem>", at = map2.id),
            flow(map1.id, props.sym, "arg", logCall1.id),
            flow(map2.id, props.sym, "arg", logCall2.id),
            flow(props.sym, inLog.id, "read"),
            flow(inLog.id, "${map1.id}#<elem>", "contentOf", forEach),
            flow(inLog.id, "${map2.id}#<elem>", "contentOf", forEach),
            flow("${map1.id}#<elem>", each.id, "summary", forEach),
            flow("${map2.id}#<elem>", each.id, "summary", forEach),
            flow("${map2.id}#<elem>", onlyIn2.id, "summary", forEach),
            flow(each.id, logged.id),
          ),
      ),
      Derived(),
    )

  private val logTerminals = Terminals { mapOf(logged.id to TerminalKey("sink", 1), onlyIn2.id to TerminalKey("sink", 2))[it] }

  @Test
  fun oneCallersValueReachesAnotherCallersContainerOnlyApproximately() {
    val byRef = tree(logProgram, Direction.FORWARD, setOf(value1.id), logTerminals).terminals.associate { it.path.key.ref to it.path }
    val intoOther = byRef.getValue(2)
    assertFalse(intoOther.clean)
    assertEquals(1, intoOther.cost.anyInstanceReads)
    assertTrue(intoOther.hops.zip(intoOther.states).any { (hop, state) -> logProgram.entersOtherContainer(hop, state.held) })
  }

  @Test
  fun aValueReadBackFromItsOwnContainerStaysClean() {
    val logged = tree(logProgram, Direction.FORWARD, setOf(value1.id), logTerminals).terminals.single { it.path.key.ref == 1 }.path
    assertTrue(logged.clean)
    assertTrue("${map1.id}#<elem>" in logged.hops.map { it.to }.drop(1))
    assertTrue("${map2.id}#<elem>" !in logged.hops.map { it.to })
  }

  private val localList = node(35, "callResult", f)
  private val first = node(36, "callResult", f)

  /** `f` puts its parameter into a local list and returns the list's first element, from two calls. */
  private val listProgram =
    Program(
      Facts(
        files = listOf(FileFact(FILE, ":", generated = false)),
        decls = listOf(main, f, param),
        nodes = listOf(root, arg1, arg2, inF, localList, first, end1, end2, NodeFact(call1.result!!, "callResult", main.sym, target = call1.id), NodeFact(call2.result!!, "callResult", main.sym, target = call2.id)),
        calls = listOf(call1, call2),
        args = listOf(ArgFact(call1.id, param.sym, 0, arg1.id, "positional"), ArgFact(call2.id, param.sym, 0, arg2.id, "positional")),
        flows =
          listOf(
            flow(root.id, arg1.id),
            flow(arg1.id, param.sym, "arg", call1.id),
            flow(arg2.id, param.sym, "arg", call2.id),
            flow(param.sym, inF.id, "read"),
            flow(inF.id, "${localList.id}#<elem>", at = localList.id),
            flow("${localList.id}#<elem>", first.id, "summary", first.id),
            flow(first.id, ret, "return"),
            flow(ret, call1.result, "return", call1.id),
            flow(ret, call2.result, "return", call2.id),
            flow(call1.result, end1.id),
            flow(call2.result, end2.id),
          ),
      ),
      Derived(),
    )

  @Test
  fun aReturnToACallThePathNeverEnteredIsNotClean() {
    val byRef = tree(listProgram, Direction.FORWARD, setOf(root.id), callsTerminals).terminals.associate { it.path.key.ref to it.path }
    assertTrue(byRef.getValue(1).clean)
    assertTrue(byRef.getValue(2).unmatchedReturn)
    assertFalse(byRef.getValue(2).clean)
  }

  @Test
  fun aTerminalWhoseBestPathPassesAStopTakesTheBestPathThatPassesNone() {
    val tree = tree(stopProgram, Direction.FORWARD, setOf(start.id), stopTerminals, stops = setOf("cellWrite"))
    val toGoal = tree.terminals.single { it.path.key.kind == "ui" }.path
    assertTrue(toGoal.detour)
    assertEquals(listOf(start.id) + detour.map { it.id }, toGoal.hops.map { it.from })
    assertFalse(tree.terminals.single { it.path.key.kind == "cellWrite" }.path.detour)
    val unstopped = tree(stopProgram, Direction.FORWARD, setOf(start.id), stopTerminals).terminals.single { it.path.key.kind == "ui" }.path
    assertEquals(listOf(start.id, stop.id), unstopped.hops.map { it.from })
    assertFalse(unstopped.detour)
  }

  @Test
  fun endingTheSearchOnceEveryKeepableTerminalIsDecidedKeepsTheSameTree() {
    val search = BranchSearch(stopProgram)
    fun paths(keepableSteps: Int) =
      search.search(Direction.FORWARD, setOf(start.id), stopTerminals, BranchOptions(setOf("cellWrite"), keepableSteps = keepableSteps)).paths.map { Triple(it.key, it.hops, it.detour) to it.cost }
    // No step for the keepable terminals makes the main search run to the end.
    assertEquals(paths(0), paths(1_000_000))
  }

  @Test
  fun aPathThatReadsAnotherFieldThanItBuiltIsNotClean() {
    val tree = tree(boxProgram, Direction.FORWARD, setOf(built.id), boxTerminals)
    val byRef = tree.terminals.associate { it.path.key.ref to it.path }
    assertTrue(byRef.getValue(2).fieldMismatch)
    assertFalse(byRef.getValue(2).clean)
    assertTrue(byRef.getValue(1).clean)
  }

  @Test
  fun aWriteOfOneFieldAndAReadOfAnotherThroughACellMismatch() {
    val through = tree(cellProgram, Direction.FORWARD, setOf(built.id), cellTerminals).terminals.associate { it.path.key.kind to it.path }
    assertTrue(through.getValue("ui").fieldMismatch)
    assertFalse(through.getValue("ui").clean)
    val write = cellProgram.writeAccess(through.getValue("cellWrite").hops, 3)
    val read = cellProgram.readAccess(tree(cellProgram, Direction.FORWARD, setOf(cellSlot), cellTerminals).terminals.single().path.hops, 3)
    assertEquals(listOf("a"), write)
    assertEquals(listOf("b"), read)
    assertEquals("mismatch", accessCompat(write, read))
  }

  @Test
  fun accessPathsMatchWhenOneIsAPrefixOfTheOther() {
    assertEquals("match", accessCompat(emptyList(), listOf("b")))
    assertEquals("match", accessCompat(listOf("a", "c"), listOf("a")))
    assertEquals("unknown", accessCompat(listOf("[]"), listOf("a")))
    assertEquals("unknown", accessCompat(listOf("a", "b", "c", "…"), listOf("a", "b", "c", "d")))
  }

  private fun BranchTree.pointAt(location: String): BranchTree.Point =
    points.single { it.node != 0 && nodes[it.node].state!!.location == location }

  @Test
  fun pathsThroughOneLocationUnderTwoCallsMerge() {
    val tree = tree(callsProgram, Direction.FORWARD, setOf(root.id), callsTerminals)
    assertEquals(listOf(end1.id, end2.id), tree.terminals.map { tree.nodes[it.node].state!!.location })
    val merges = tree.points.filter { it.kind == "merge" }.map { tree.nodes[it.node].state!!.location }
    assertEquals(listOf(param.sym, param.sym), merges)
  }

  @Test
  fun eachTerminalsSegmentsChainToTheTracePath() {
    for ((program, terminals, root) in listOf(Triple(callsProgram, callsTerminals, root.id), Triple(boxProgram, boxTerminals, built.id))) {
      val tree = tree(program, Direction.FORWARD, setOf(root), terminals)
      assertTrue(tree.terminals.isNotEmpty())
      for (terminal in tree.terminals) {
        val goal = tree.nodes[terminal.node].state!!.location
        val run = ValueSearch(program, TraceOptions().searchBudget).run(setOf(root), ValueGoal.Locations(setOf(goal)))
        assertEquals(run.hopsTo(run.end!!), tree.hopNodes(terminal).map { tree.nodes[it].step })
      }
    }
  }

  @Test
  fun aJoinNamesTheOtherValuesBuiltInAndASplitTheOtherPropertiesRead() {
    val tree = tree(boxProgram, Direction.FORWARD, setOf(built.id), boxTerminals)
    val atBox = tree.points.indexOf(tree.pointAt(box.result!!))
    val siblings = tree.siblings.filter { it.point == atBox }.associate { s -> s.kind to s.values.map { it.location to it.name } }
    assertEquals(mapOf("join" to listOf(sibling.id to "b"), "split" to listOf(readC.id to "c")), siblings)
  }

  @Test
  fun aReadOfAnotherFieldThanTheOneBuiltInIsAFieldMismatch() {
    val tree = tree(boxProgram, Direction.FORWARD, setOf(built.id), boxTerminals)
    val mismatched = tree.nodes.drop(1).filter { it.fieldMismatch != null }.map { it.state!!.location to it.fieldMismatch }
    assertEquals(listOf(readB.id to "a"), mismatched)
    val toB = tree.terminals.single { it.path.key.ref == 2 }.path.hops
    assertEquals(listOf(null, "a", null), boxProgram.fieldMismatches(toB))
  }

  @Test
  fun aBackwardTreeEndsAtTheRoot() {
    val tree = tree(boxProgram, Direction.BACKWARD, setOf(gotA.id), boxTerminals)
    assertEquals(listOf(sibling.id), tree.terminals.map { tree.nodes[it.node].state!!.location })
    val hops = tree.hopNodes(tree.terminals.single()).map { tree.nodes[it].step!! }
    assertEquals(listOf(sibling.id, box.result, readA.id), hops.map { it.from })
    assertEquals(gotA.id, hops.last().to)
  }

  private val callArgs = Terminals { mapOf(arg1.id to TerminalKey("entry", 1), arg2.id to TerminalKey("entry", 2))[it] }

  @Test
  fun aBackwardTreeLeavesOutATerminalWhosePathReturnsThroughAnotherCall() {
    val tree = tree(callsProgram, Direction.BACKWARD, setOf(end1.id), callArgs)
    assertEquals(listOf(arg1.id), tree.terminals.map { tree.nodes[it.node].state!!.location })
    val costs = CostsToGoal(callsProgram, setOf(end1.id), 1000)
    assertEquals(null, costs.rest(ValueState(arg2.id, emptyList())))
    assertEquals(null, costs.rest(ValueState(inF.id, listOf(call2.id))))
    assertEquals(PathCost(0, 0, 0, 0, 3), costs.rest(ValueState(inF.id, listOf(call1.id))))
  }

  @Test
  fun eachBackwardTerminalsPathCostsWhatTraceFinds() {
    for ((program, terminals, root) in listOf(Triple(callsProgram, callArgs, end1.id), Triple(boxProgram, boxTerminals, gotA.id), Triple(listProgram, callArgs, end1.id))) {
      val tree = tree(program, Direction.BACKWARD, setOf(root), terminals)
      assertTrue(tree.terminals.isNotEmpty())
      for (terminal in tree.terminals) {
        val start = terminal.path.states.first().location
        val run = ValueSearch(program, TraceOptions().searchBudget).run(setOf(start), ValueGoal.Locations(setOf(root)))
        assertEquals(run.cost(run.end!!), terminal.path.cost)
        assertEquals(run.count(run.end!!), terminal.path.equalCost)
      }
    }
  }

  @Test
  fun aSearchSteeredByCostsToGoalFindsThePlainSearchsCost() {
    for (program in listOf(callsProgram, listProgram, logProgram, boxProgram, cellProgram, shortcutProgram)) {
      val locations = program.valueEdges.keys + program.valueEdges.values.flatten().map { it.to }
      for (goal in locations) for (depth in 0..2) {
        val costs = CostsToGoal(program, setOf(goal), 1000, callDepth = depth)
        for (start in locations) {
          val plain = ValueSearch(program, 1000).run(setOf(start), ValueGoal.Locations(setOf(goal)))
          val steered = ValueSearch(program, 1000).run(setOf(start), ValueGoal.Locations(setOf(goal)), rest = costs::rest)
          assertEquals(plain.end?.let(plain::cost), steered.end?.let(steered::cost), "$start to $goal at depth $depth")
        }
      }
    }
  }

  /** Every call list [Program.callsAfter] takes into a list a [KnownCalls] admits is one the lists [Program.callsBefore] gives admit. */
  @Test
  fun callsBeforeAdmitsEveryListThatLeadsIntoTheCallsAfter() {
    for (program in listOf(callsProgram, listProgram, logProgram)) {
      val entries = listOf(call1.id, call2.id, logCall1.id, logCall2.id)
      val lists = listOf(emptyList<String>()) + entries.map { listOf(it) } + entries.flatMap { a -> entries.map { b -> listOf(a, b) } }
      for (edge in program.valueEdges.values.flatten()) for (before in lists) {
        val after = program.callsAfter(before, edge, null, null) ?: continue
        for (known in listOf(KnownCalls(after, exact = true)) + after.indices.map { KnownCalls(after.drop(it), exact = false) } + KnownCalls.ANY) {
          for (depth in 0..2) assertTrue(program.callsBefore(edge, null, null, known, depth).any { it.admits(before) }, "$edge from $before to $known")
        }
      }
    }
  }

  /** As [callsProgram], and `root` also reaches `p` directly, by an edge that keeps no calls. */
  private val shortcutProgram =
    Program(callsProgram.facts.copy(flows = callsProgram.facts.flows + flow(root.id, param.sym)), Derived())

  @Test
  fun aStateThatKnowsMoreCallsThanOneAlreadySettledIsNotExpanded() {
    val run = ValueSearch(shortcutProgram, TraceOptions().searchBudget).run(setOf(root.id), ValueGoal.Everything)
    assertEquals(listOf(emptyList<String>()), run.settled.filter { it.location == param.sym }.map { it.calls })
    val tree = tree(shortcutProgram, Direction.FORWARD, setOf(root.id), callsTerminals)
    assertEquals(listOf(end1.id, end2.id), tree.terminals.map { tree.nodes[it.node].state!!.location })
  }

  private val beside = node(0, "localRef")

  /**
   * As [callsProgram], and `root` also reaches `p` through `beside`, by an edge that keeps no calls:
   * `p` with no calls and `p` inside either call cost the same, and each call's result is reached
   * from `p` with no calls and from `p` inside that call.
   */
  private val tiedProgram =
    Program(callsProgram.facts.copy(nodes = callsProgram.facts.nodes + beside, flows = callsProgram.facts.flows + flow(root.id, beside.id) + flow(beside.id, param.sym)), Derived())

  @Test
  fun pathsThroughAStateThatKnowsMoreCallsAtTheSameCostAreCounted() {
    val run = ValueSearch(tiedProgram, TraceOptions().searchBudget).run(setOf(root.id), ValueGoal.Everything)
    assertEquals(2, run.count(ValueState(end1.id, emptyList())))
    assertEquals(2, run.count(ValueState(end2.id, emptyList())))
    val traced = ValueSearch(tiedProgram, TraceOptions().searchBudget).run(setOf(root.id), ValueGoal.Locations(setOf(end1.id)))
    assertEquals(2, traced.count(traced.end!!))
  }

  @Test
  fun aCleanOnlySearchSettlesNoStateBehindAGuess() {
    val all = ValueSearch(logProgram, TraceOptions().searchBudget).run(setOf(value1.id), ValueGoal.Everything)
    val clean = ValueSearch(logProgram, TraceOptions().searchBudget).run(setOf(value1.id), ValueGoal.Everything, cleanOnly = true)
    assertTrue(onlyIn2.id in all.settled.map { it.location })
    assertFalse(onlyIn2.id in clean.settled.map { it.location })
    assertEquals(all.settled.filter { it.location == logged.id }.minOf { all.cost(it)!! }, clean.settled.filter { it.location == logged.id }.minOf { clean.cost(it)!! })
  }

  @Test
  fun treesAreTheSameOnEveryRun() {
    fun render(t: BranchTree) =
      t.points.map { "${it.kind} ${t.nodes[it.node].state?.location}" } + t.segments.map { "${it.a}-${it.b} ${it.hops}" } + t.terminals.map { "${it.path.key} ${it.segments}" }
    val first = render(tree(callsProgram, Direction.FORWARD, setOf(root.id), callsTerminals))
    repeat(3) { assertEquals(first, render(tree(callsProgram, Direction.FORWARD, setOf(root.id), callsTerminals))) }
  }
}
