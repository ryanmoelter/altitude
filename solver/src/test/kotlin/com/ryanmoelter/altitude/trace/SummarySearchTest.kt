package com.ryanmoelter.altitude.trace

import com.ryanmoelter.altitude.facts.ArgFact
import com.ryanmoelter.altitude.facts.CallFact
import com.ryanmoelter.altitude.facts.DeclFact
import com.ryanmoelter.altitude.facts.Derived
import com.ryanmoelter.altitude.facts.Facts
import com.ryanmoelter.altitude.facts.FileFact
import com.ryanmoelter.altitude.facts.FlowFact
import com.ryanmoelter.altitude.facts.NodeFact
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val FILE = "src/App.kt"

/**
 * Forward trees searched over call summaries, against fixtures where `main` calls `f` from two
 * sites: each call's result must come back to the site that made it, recursion inside `f` must
 * end, and equal-cost paths on both sides of a call multiply into the terminal's count.
 */
class SummarySearchTest {
  private val main = DeclFact("fun:app/main()", "fun", "main", "file:$FILE", FILE, "1:1-20:1")
  private val f = DeclFact("fun:app/f()", "fun", "f", "file:$FILE", FILE, "30:1-40:1")
  private val param = DeclFact("fun:app/f()#p", "param", "p", f.sym, FILE, "30:7-30:8", index = 0)
  private val ret = "${f.sym}#<ret>"

  private fun at(line: Int, kind: String) = "$FILE:$line:1-$line:9:$kind"

  private fun node(line: Int, kind: String, scope: DeclFact = main, target: String? = null) = NodeFact(at(line, kind), kind, scope.sym, target = target)

  private fun flow(from: String, to: String, kind: String = "assign", at: String = from) = FlowFact(from, to, kind, at)

  private fun call(line: Int, caller: DeclFact = main) = CallFact(at(line, "call"), caller.sym, f.sym, "static", targetInSource = true, result = at(line, "callResult"))

  private val root = node(1, "localRef")
  private val left = node(2, "localRef")
  private val right = node(3, "localRef")
  private val arg1 = node(10, "localRef")
  private val arg2 = node(11, "localRef")
  private val call1 = call(10)
  private val call2 = call(11)
  private val inF = node(31, "paramRef", f, target = param.sym)
  private val viaA = node(32, "localRef", f)
  private val viaB = node(33, "localRef", f)
  private val inner = call(34, f)
  private val innerArg = node(34, "localRef", f)
  private val end1 = node(12, "localRef")
  private val end2 = node(13, "localRef")

  private val terminals = Terminals { mapOf(end1.id to TerminalKey("sink", 1), end2.id to TerminalKey("sink", 2))[it] }

  /**
   * `root` reaches `arg1` two ways and `f`'s parameter reaches its return two ways, at equal cost.
   * With [recursive], `f` also passes its value to itself and returns that call's result.
   */
  private fun program(recursive: Boolean = false): Program {
    val calls = listOf(call1, call2) + if (recursive) listOf(inner) else emptyList()
    val nodes = listOf(root, left, right, arg1, arg2, inF, viaA, viaB, end1, end2) + calls.map { NodeFact(it.result!!, "callResult", it.callerDecl, target = it.id) } + if (recursive) listOf(innerArg) else emptyList()
    val args = calls.map { ArgFact(it.id, param.sym, 0, if (it == inner) innerArg.id else if (it == call1) arg1.id else arg2.id, "positional") }
    val flows =
      listOf(
        flow(root.id, left.id),
        flow(root.id, right.id),
        flow(left.id, arg1.id),
        flow(right.id, arg1.id),
        flow(root.id, arg2.id),
        flow(arg1.id, param.sym, "arg", call1.id),
        flow(arg2.id, param.sym, "arg", call2.id),
        flow(param.sym, inF.id, "read"),
        flow(inF.id, viaA.id),
        flow(inF.id, viaB.id),
        flow(viaA.id, ret, "return"),
        flow(viaB.id, ret, "return"),
        flow(ret, call1.result!!, "return", call1.id),
        flow(ret, call2.result!!, "return", call2.id),
        flow(call1.result!!, end1.id),
        flow(call2.result!!, end2.id),
      ) +
        if (recursive) {
          listOf(
            flow(inF.id, innerArg.id),
            flow(innerArg.id, param.sym, "arg", inner.id),
            flow(ret, inner.result!!, "return", inner.id),
            flow(inner.result!!, ret, "return"),
          )
        } else {
          emptyList()
        }
    return Program(Facts(files = listOf(FileFact(FILE, ":", generated = false)), decls = listOf(main, f, param), nodes = nodes, calls = calls, args = args, flows = flows), Derived())
  }

  private fun paths(search: BranchSearch, root: Set<String> = setOf(this.root.id)): Map<TerminalKey, BranchPath> =
    search.search(Direction.FORWARD, root, terminals, BranchOptions(emptySet())).paths.associateBy { it.key }

  private fun summarized(program: Program) = BranchSearch(program, terminals)

  @Test
  fun eachCallsResultReturnsToTheCallThatMadeIt() {
    val byKey = paths(summarized(program()))
    val first = byKey.getValue(TerminalKey("sink", 1))
    assertTrue(call1.result in first.hops.map { it.to })
    assertTrue(call2.result !in first.hops.map { it.to })
    assertFalse(first.unmatchedReturn)
    assertFalse(byKey.getValue(TerminalKey("sink", 2)).unmatchedReturn)
  }

  @Test
  fun aStateOnASummarizedPathKnowsTheCallItIsIn() {
    val path = paths(summarized(program())).getValue(TerminalKey("sink", 1))
    val calls = path.states.associate { it.location to it.calls }
    assertEquals(listOf(call1.id), calls.getValue(inF.id))
    assertEquals(emptyList(), calls.getValue(end1.id))
    assertEquals(path.cost, replay(program(), path.states.first().location, path.hops, null)!!.second)
  }

  @Test
  fun equalCostPathsBeforeAndInsideACallMultiply() {
    // Two ways to `arg1` times two ways through `f`.
    assertEquals(4, paths(summarized(program())).getValue(TerminalKey("sink", 1)).equalCost)
    assertEquals(2, paths(summarized(program())).getValue(TerminalKey("sink", 2)).equalCost)
  }

  @Test
  fun aRecursiveCallEndsAndReturnsWhereItWasEntered() {
    val program = program(recursive = true)
    val summarized = paths(summarized(program))
    val plain = paths(BranchSearch(program))
    assertEquals(plain.keys, summarized.keys)
    for ((key, path) in summarized) {
      assertEquals(plain.getValue(key).cost, path.cost)
      assertFalse(path.unmatchedReturn)
    }
  }

  @Test
  fun summarizedTreesMatchTheValueSearchsCosts() {
    val program = program()
    for (start in listOf(root.id, arg1.id, inF.id)) {
      val plain = paths(BranchSearch(program), setOf(start))
      val summarized = paths(summarized(program), setOf(start))
      assertEquals(plain.mapValues { it.value.cost }, summarized.mapValues { it.value.cost }, "from $start")
    }
  }

  @Test
  fun searchesOnSeveralThreadsFindWhatOneFindsAlone() {
    val program = program(recursive = true)
    val roots = listOf(root.id, left.id, arg1.id, arg2.id, inF.id).map { setOf(it) }
    val options = BranchOptions(emptySet())
    fun render(search: BranchSearch, root: Set<String>) =
      search.search(Direction.FORWARD, root, terminals, options).paths.joinToString { "${it.key} ${it.cost} ${it.equalCost} ${it.hops}" }
    val serial = summarized(program).also { it.prepareForward(roots, options) }.let { search -> roots.map { render(search, it) } }
    val shared = summarized(program).also { it.prepareForward(roots, options) }
    val pool = Executors.newFixedThreadPool(4)
    try {
      val parallel = pool.invokeAll(roots.map { Callable { render(shared, it) } }).map { it.get() }
      assertEquals(serial, parallel)
    } finally {
      pool.shutdown()
    }
  }
}
