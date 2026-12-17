package com.ryanmoelter.altitude.trace

import com.ryanmoelter.altitude.facts.FlowFact
import com.ryanmoelter.altitude.solver.withoutContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class Direction(val label: String) {
  /** From the root to where its value goes. */
  FORWARD("forward"),

  /** From where the root's value comes from to the root. */
  BACKWARD("backward"),
}

/**
 * A place a branch tree ends: `boundary`, `cellWrite`, `cellRead`, `ui`, `entry` or `sink`. [ref]
 * is an index whose list depends on [kind]; the classifier that made the key knows which. [at]
 * splits one [ref] into several terminals, such as the values a composable reads.
 */
data class TerminalKey(val kind: String, val ref: Int, val at: String? = null) : Comparable<TerminalKey> {
  override fun compareTo(other: TerminalKey): Int =
    compareValuesBy(this, other, { TERMINAL_KINDS.indexOf(it.kind) }, { it.ref }, { it.at ?: "" })
}

val TERMINAL_KINDS = listOf("boundary", "cellWrite", "cellRead", "ui", "entry", "sink")

/** The terminals of one tree, by the location the tree reaches them at. */
fun interface Terminals {
  fun classify(location: String): TerminalKey?
}

class BranchOptions(
  /** Terminal kinds a path may not pass through; a terminal behind one is left out. */
  val stops: Set<String>,
  /** Search steps a forward tree's search may take. */
  val forwardSteps: Int = 50_000_000,
  /** Steps of the search for the terminals a forward tree can keep, past which the main search runs to the end. */
  val keepableSteps: Int = 1_000_000,
  /** States each backward search from the root may settle. */
  val backwardStates: Int = 3_000_000,
  /** Steps of each backward terminal's own search, as `trace --value` allows. */
  val legSteps: Int = TraceOptions().searchBudget,
)

/**
 * The best path between the root and one terminal, in data-flow order. A [detour] is the best path
 * that passes no stop, found because the best path overall passes one; `trace` prints the other.
 */
class BranchPath(
  val key: TerminalKey,
  val states: List<ValueState>,
  val hops: List<FlowFact>,
  val cost: PathCost,
  val equalCost: Long,
  val detour: Boolean = false,
  val fieldMismatch: Boolean = false,
  val unmatchedReturn: Boolean = false,
) {
  val clean: Boolean
    get() = cost.anyInstanceReads == 0 && cost.stagedHops == 0 && !fieldMismatch && !unmatchedReturn
}

class BranchSearchResult(val paths: List<BranchPath>, val truncated: Boolean)

/**
 * Finds the best path between a root and every terminal, under the ranking of `trace --value`. A
 * forward search runs `trace`'s own search from the root and keeps going, so the first state it
 * settles at a terminal ends the path `trace` would print to that terminal. A path that passes a
 * terminal of a [BranchOptions.stops] kind is left out, rather than the search stopping there,
 * because stopping would change which of two equal-cost paths the search reaches first.
 *
 * Backward, one search from the root over reversed edges, [CostsToGoal], says what the rest of a
 * path to the root costs at least from every state. A forward search from each terminal steers by
 * it, so it finds the cost `trace` would, without first settling everything cheaper; among paths of
 * equal cost it may take another than `trace` prints.
 */
class BranchSearch(private val program: Program, private val forwardCandidates: Terminals? = null) {
  private val predecessors: Map<String, List<String>> by lazy {
    val out = HashMap<String, MutableList<String>>()
    for (edges in program.valueEdges.values) for (edge in edges) out.getOrPut(edge.to) { ArrayList() } += edge.from
    out
  }

  fun search(direction: Direction, root: Set<String>, terminals: Terminals, options: BranchOptions): BranchSearchResult =
    when (direction) {
      Direction.FORWARD -> if (forwardCandidates != null) forwardBySummaries(root, terminals, options, forwardCandidates) else forward(root, terminals, options)
      Direction.BACKWARD -> backward(root, terminals, options)
    }

  private var factTable: FactTable? = null
  private val facts: FactTable get() = factTable ?: FactTable(program).also { factTable = it }
  private val mainSummaries = HashMap<Terminals, Summaries>()
  private val detourSummaries = HashMap<Pair<Terminals, Set<String>>, Summaries>()
  private val fallbackCount = AtomicInteger()
  val fallbacks: Int get() = fallbackCount.get()
  val debugBlocked: MutableMap<TerminalKey, BranchPath> = ConcurrentHashMap()

  /**
   * Builds the summaries forward searches from [roots] with [options] read, and freezes them, after
   * which those searches may run on several threads at once. Without summaries it does nothing.
   */
  fun prepareForward(roots: Collection<Set<String>>, options: BranchOptions): Boolean {
    val candidates = forwardCandidates ?: return false
    val starts = roots.flatMapTo(HashSet()) { it }
    mainSummaries(candidates).close(starts)
    detourSummaries(candidates, options).close(starts)
    facts.frozen = true
    return true
  }

  /** Drops the summaries once no forward search will run again; a later one builds them anew. */
  fun releaseForward() {
    mainSummaries.clear()
    detourSummaries.clear()
    factTable = null
  }

  private fun mainSummaries(candidates: Terminals): Summaries =
    mainSummaries.getOrPut(candidates) { Summaries(facts, null, cleanOnly = false, visit = { candidates.classify(it) != null }) }

  private fun detourSummaries(candidates: Terminals, options: BranchOptions): Summaries =
    detourSummaries.getOrPut(candidates to options.stops) { Summaries(facts, { isStop(it, candidates, options) }, cleanOnly = true, visit = { candidates.classify(it) != null }) }

  private fun forwardBySummaries(root: Set<String>, terminals: Terminals, options: BranchOptions, candidates: Terminals): BranchSearchResult {
    val noted = { location: String -> candidates.classify(location) != null }
    val main = mainSummaries(candidates)
    if (DEBUG) debugBlocked.clear()
    val t0 = System.nanoTime()
    val run = SummaryRun(main, root, null).run()
    val t1 = System.nanoTime()
    var tKeys = 0L
    var nPaths = 0
    val seen = root.mapNotNullTo(HashSet()) { terminals.classify(it) }
    val paths = ArrayList<BranchPath>()
    val blocked = HashSet<TerminalKey>()
    val keyed = byKey(run, terminals, noted, root)
    tKeys = System.nanoTime() - t1
    val memo = run.StopMemo { location -> if (location in root) null else terminals.classify(location)?.takeIf { it.kind in options.stops } }
    for ((key, arrivals) in keyed) {
      if (key in seen) continue
      for (arrival in arrivals) {
        nPaths++
        val passes = run.stopsBefore(arrival, memo)?.passes(key) ?: Passes.NOTHING
        if (DEBUG) {
          val path = summarizedPath(key, run, arrival, arrivals, detour = false)
          check(passes == passes(path.states, root, key, terminals, options)) { "stops along the back-pointers disagree with the path to $key" }
          if (passes == Passes.STOP) debugBlocked[key] = path
        }
        when (passes) {
          Passes.NOTHING -> paths += summarizedPath(key, run, arrival, arrivals, detour = false)
          Passes.SAME_REF -> continue
          Passes.STOP -> blocked += key
        }
        break
      }
    }
    val t2 = System.nanoTime()
    var detourNodes = 0
    var fallback = "none"
    if (blocked.isNotEmpty()) {
      val shared = detourSummaries(candidates, options)
      val detour = SummaryRun(shared, root) { isStop(it, terminals, options) }.run()
      detourNodes = detour.nodes.size
      if (detour.needsFallback) {
        fallbackCount.incrementAndGet()
        val old = ValueSearch(program, options.forwardSteps).run(root, ValueGoal.Everything, stop = { isStop(it, terminals, options) }, cleanOnly = true)
        fallback = if (old.exhausted) "exhausted" else "complete"
        for (state in old.settled) {
          val key = terminals.classify(state.location)?.takeIf { it in blocked } ?: continue
          blocked -= key
          path(key, old, state, detour = true).takeIf { it.clean }?.let { paths += it }
        }
      } else {
        for ((key, arrivals) in byKey(detour, terminals, noted, root)) {
          if (key !in blocked) continue
          summarizedPath(key, detour, arrivals.first(), arrivals, detour = true).takeIf { it.clean }?.let { paths += it }
        }
      }
    }
    if (System.getProperty("altitude.summaryDebug") == "true") {
      val t3 = System.nanoTime()
      System.err.println("TIMES run=${(t1 - t0) / 1_000_000} nodes=${run.nodes.size} keys=${tKeys / 1_000_000} paths=${(t2 - t1 - tKeys) / 1_000_000} nPaths=$nPaths detour=${(t3 - t2) / 1_000_000} detourNodes=$detourNodes blocked=${blocked.size} fallback=$fallback mainItems=${main.itemCount} facts=${facts.facts.size}")
    }
    return BranchSearchResult(paths.sortedBy { it.key }, false)
  }

  /** Each terminal's arrivals, cheapest first. */
  private fun byKey(run: SummaryRun, terminals: Terminals, noted: (String) -> Boolean, root: Set<String>): Map<TerminalKey, List<SummaryRun.Arrival>> {
    val out = HashMap<TerminalKey, MutableList<SummaryRun.Arrival>>()
    val keys = HashMap<String, TerminalKey?>()
    for (arrival in run.arrivals(noted)) {
      val location = facts.location(arrival.fact)
      if (location in root) continue
      val key = keys.getOrPut(location) { terminals.classify(location) } ?: continue
      if (run.covered(arrival)) continue
      out.getOrPut(key) { ArrayList() } += arrival
    }
    val order = compareBy<SummaryRun.Arrival>({ it.cost }, { it.order })
    return out.mapValues { (_, list) -> list.sortedWith(order) }
  }

  /** [arrival]'s path; it counts every equal-cost path into the same fact. */
  private fun summarizedPath(key: TerminalKey, run: SummaryRun, arrival: SummaryRun.Arrival, arrivals: List<SummaryRun.Arrival>, detour: Boolean): BranchPath {
    val found = run.path(arrival)
    val hops = found.hops
    val (states, cost) = checkNotNull(replay(program, found.start, hops, facts.held)) { "a summarized path does not replay" }
    check(cost == arrival.cost) { "a summarized path replays at $cost, not ${arrival.cost}" }
    var count = 0L
    for (other in arrivals) if (other.fact == arrival.fact && other.cost == arrival.cost) count = minOf(count + other.count, PATH_COUNT_CAP)
    return BranchPath(
      key, states, hops, cost, count, detour,
      fieldMismatch = program.fieldMismatches(hops).any { it != null },
      unmatchedReturn = program.unmatchedReturns(hops, states).isNotEmpty(),
    )
  }

  private fun forward(root: Set<String>, terminals: Terminals, options: BranchOptions): BranchSearchResult {
    debugBlocked.clear()
    val seen = root.mapNotNullTo(HashSet()) { terminals.classify(it) }
    val undecided = keepable(root, terminals, options)?.let { it - seen }?.toMutableSet()
    val paths = ArrayList<BranchPath>()
    val blocked = HashSet<TerminalKey>()
    val run =
      ValueSearch(program, options.forwardSteps).run(root, ValueGoal.Everything) { search, state ->
        val key = terminals.classify(state.location)?.takeIf { state.location !in root }
        // A later state at a blocked terminal costs more than its best path; the detour search owns it.
        if (key != null && key !in seen && key !in blocked) {
          when (passes(search.statesTo(state), root, key, terminals, options)) {
            Passes.NOTHING -> {
              seen += key
              paths += path(key, search, state, detour = false)
              undecided?.remove(key)
            }
            Passes.SAME_REF -> {}
            Passes.STOP -> {
              blocked += key
              undecided?.remove(key)
              if (System.getProperty("altitude.summaryDebug") == "true") debugBlocked[key] = path(key, search, state, detour = false)
            }
          }
        }
        undecided?.isEmpty() == true
      }
    blocked -= seen
    var exhausted = run.exhausted
    if (blocked.isNotEmpty()) {
      val detour = ValueSearch(program, options.forwardSteps).run(root, ValueGoal.Everything, stop = { isStop(it, terminals, options) }, cleanOnly = true)
      exhausted = exhausted || detour.exhausted
      for (state in detour.settled) {
        val key = terminals.classify(state.location)?.takeIf { it in blocked } ?: continue
        blocked -= key
        // Nearly every detour around a stop crosses an any-instance read: a guess, not a route.
        path(key, detour, state, detour = true).takeIf { it.clean }?.let { paths += it }
      }
    }
    return BranchSearchResult(paths.sortedBy { it.key }, exhausted)
  }

  /**
   * The terminals some path that passes no stop reaches, or null when the search for them takes
   * more than [BranchOptions.keepableSteps]. A terminal the tree keeps is one, and so is one that
   * gets a detour, because neither search crosses a stop. Once each has its first state settled,
   * the main search has decided everything the tree takes from it.
   */
  private fun keepable(root: Set<String>, terminals: Terminals, options: BranchOptions): Set<TerminalKey>? {
    val run = ValueSearch(program, options.keepableSteps).run(root, ValueGoal.Everything, stop = { isStop(it, terminals, options) })
    if (run.exhausted) return null
    return run.settled.mapNotNullTo(HashSet()) { state -> terminals.classify(state.location)?.takeIf { state.location !in root } }
  }

  private fun path(key: TerminalKey, run: ValueSearch.Run, end: ValueState, detour: Boolean): BranchPath {
    val hops = run.hopsTo(end)
    val states = run.statesTo(end)
    return BranchPath(
      key, states, hops, run.cost(end)!!, run.count(end), detour,
      fieldMismatch = program.fieldMismatches(hops).any { it != null },
      unmatchedReturn = program.unmatchedReturns(hops, states).isNotEmpty(),
    )
  }

  private fun isStop(location: String, terminals: Terminals, options: BranchOptions): Boolean = terminals.classify(location)?.let { it.kind in options.stops } == true

  private fun passes(states: List<ValueState>, start: Set<String>, own: TerminalKey, terminals: Terminals, options: BranchOptions): Passes {
    var out = Passes.NOTHING
    for (s in states.subList(1, states.size - 1)) {
      if (s.location in start) continue
      val key = terminals.classify(s.location) ?: continue
      if (key == own || key.kind !in options.stops) continue
      if (key.kind != own.kind || key.ref != own.ref) return Passes.STOP
      out = Passes.SAME_REF
    }
    return out
  }

  private fun passesStop(states: List<ValueState>, start: Set<String>, own: TerminalKey, terminals: Terminals, options: BranchOptions): Boolean =
    passes(states, start, own, terminals, options) != Passes.NOTHING

  private fun backward(root: Set<String>, terminals: Terminals, options: BranchOptions): BranchSearchResult {
    val reaching = HashSet(root)
    val queue = ArrayDeque(root.sorted())
    while (queue.isNotEmpty()) for (p in predecessors[queue.removeFirst()].orEmpty()) if (reaching.add(p)) queue += p
    val own = root.mapNotNullTo(HashSet()) { terminals.classify(it) }
    val starts = sortedMapOf<TerminalKey, MutableSet<String>>()
    for (location in reaching) {
      if (location in root) continue
      val key = terminals.classify(location)?.takeIf { it !in own } ?: continue
      starts.getOrPut(key) { sortedSetOf() } += location
    }
    val toRoot = CostsToGoal(program, root, options.backwardStates)
    var cleanToRoot: CostsToGoal? = null
    val paths = ArrayList<BranchPath>()
    var legTruncated = false
    for ((key, locations) in starts) {
      if (locations.none { toRoot.rest(ValueState(it, emptyList())) != null }) continue
      var run = ValueSearch(program, options.legSteps).run(locations, ValueGoal.Locations(root), rest = within(reaching, toRoot))
      if (run.exhausted) legTruncated = true
      var end = run.end ?: continue
      var detour = false
      if (passesStop(run.statesTo(end), locations, key, terminals, options)) {
        val clean = cleanToRoot ?: CostsToGoal(program, root, options.backwardStates, stop = { isStop(it, terminals, options) }, cleanOnly = true).also { cleanToRoot = it }
        if (locations.none { clean.rest(ValueState(it, emptyList())) != null }) continue
        run = ValueSearch(program, options.legSteps).run(locations, ValueGoal.Locations(root), stop = { isStop(it, terminals, options) }, rest = within(reaching, clean), cleanOnly = true)
        if (run.exhausted) legTruncated = true
        end = run.end ?: continue
        detour = true
      }
      path(key, run, end, detour).takeIf { !detour || it.clean }?.let { paths += it }
    }
    return BranchSearchResult(paths, toRoot.truncated || cleanToRoot?.truncated == true || legTruncated)
  }

  /** A truncated [costs] knows nothing of the states it did not settle; outside [reaching] none reach the root. */
  private fun within(reaching: Set<String>, costs: CostsToGoal): (ValueState) -> PathCost? = { s -> if (s.location in reaching) costs.rest(s) else null }
}

/**
 * The best paths of a [BranchSearchResult] merged into one tree: paths share a node while they
 * share a prefix from the root, a hop and the state it reaches. Node 0 is the root.
 */
class BranchTree(
  val direction: Direction,
  val root: Set<String>,
  val stops: Set<String>,
  val truncated: Boolean,
  val paths: List<BranchPath>,
  program: Program,
) {
  /**
   * [step] joins the node to its parent. [state] is the node's own state: where the hop lands going
   * forward, where it leaves from going backward. [upstream] is the hop's starting state.
   */
  class Node(val parent: Int, val step: FlowFact?, val state: ValueState?, val upstream: ValueState?) {
    val children = ArrayList<Int>()
    var fieldMismatch: String? = null
    var unmatchedReturn = false
  }

  class Point(val node: Int, val kind: String)

  /** [hops] are node indices, one per hop, in data-flow order; [a] and [b] are point indices in that order too. */
  class Segment(val a: Int, val b: Int, val hops: List<Int>)

  class Terminal(val path: BranchPath, val node: Int, val point: Int, val segments: List<Int>)

  class Sibling(val point: Int, val kind: String, val values: List<SiblingValue>)

  class SiblingValue(val location: String, val name: String?)

  val nodes = ArrayList<Node>().apply { add(Node(-1, null, null, null)) }
  val points: List<Point>
  val segments: List<Segment>
  val terminals: List<Terminal>
  val siblings: List<Sibling>

  init {
    val index = HashMap<Pair<Int, Pair<FlowFact, ValueState>>, Int>()
    val ends = ArrayList<Int>()
    for (path in paths) {
      val mismatches = program.fieldMismatches(path.hops)
      val unmatched = program.unmatchedReturns(path.hops, path.states)
      val steps = path.hops.indices.let { if (direction == Direction.FORWARD) it.toList() else it.reversed() }
      var current = 0
      for (i in steps) {
        val upstream = path.states[i]
        val downstream = path.states[i + 1]
        val own = if (direction == Direction.FORWARD) downstream else upstream
        val edge = path.hops[i]
        current = index.getOrPut(current to (edge to own)) {
          nodes += Node(current, edge, own, upstream)
          nodes[current].children += nodes.size - 1
          nodes.size - 1
        }
        mismatches[i]?.let { if (nodes[current].fieldMismatch == null) nodes[current].fieldMismatch = it }
        if (i in unmatched) nodes[current].unmatchedReturn = true
      }
      ends += current
    }
    val flags = Array(nodes.size) { sortedSetOf<String>() }
    flags[0] += "root"
    for (end in ends) flags[end] += "terminal"
    for ((i, node) in nodes.withIndex()) if (node.children.size >= 2) flags[i] += "branch"
    val multiplicity = nodes.drop(1).groupingBy { withoutContext(it.state!!.location) }.eachCount()
    fun shared(i: Int) = i != 0 && (multiplicity[withoutContext(nodes[i].state!!.location)] ?: 0) > 1
    for (i in 1 until nodes.size) {
      val node = nodes[i]
      if (shared(i) && !shared(node.parent)) flags[i] += "merge"
      val downstream = if (direction == Direction.FORWARD) i else node.parent
      val upstream = if (direction == Direction.FORWARD) node.parent else i
      if (node.step!!.kind == "partOf") flags[downstream] += "join"
      if (node.step.kind == "memberOf") flags[upstream] += "split"
    }
    val pointOf = IntArray(nodes.size) { -1 }
    val pointList = ArrayList<Point>()
    for (i in nodes.indices) {
      val kind = POINT_KINDS.firstOrNull { it in flags[i] } ?: continue
      pointOf[i] = pointList.size
      pointList += Point(i, kind)
    }
    points = pointList
    val segmentInto = IntArray(nodes.size) { -1 }
    val segmentList = ArrayList<Segment>()
    for (point in pointList) {
      if (point.node == 0) continue
      val walk = ArrayList<Int>()
      var current = point.node
      while (pointOf[current] < 0 || current == point.node) {
        walk += current
        current = nodes[current].parent
      }
      val near = pointOf[current]
      segmentInto[point.node] = segmentList.size
      segmentList +=
        if (direction == Direction.FORWARD) Segment(near, pointOf[point.node], walk.asReversed().toList())
        else Segment(pointOf[point.node], near, walk)
    }
    segments = segmentList
    terminals =
      paths.mapIndexed { i, path ->
        val chain = ArrayList<Int>()
        var current = ends[i]
        while (current != 0) {
          if (pointOf[current] >= 0) chain += segmentInto[current]
          current = nodes[current].parent
        }
        Terminal(path, ends[i], pointOf[ends[i]], if (direction == Direction.FORWARD) chain.asReversed() else chain)
      }
    siblings = siblingsOf(program, flags, pointOf)
  }

  /** The other arguments built into each object a path joins, and the other properties read where one splits. */
  private fun siblingsOf(program: Program, flags: Array<out Set<String>>, pointOf: IntArray): List<Sibling> {
    val joins = sortedMapOf<Int, MutableSet<String>>()
    val splits = sortedMapOf<Int, MutableSet<String>>()
    val objects = HashMap<Int, String>()
    for (i in 1 until nodes.size) {
      val node = nodes[i]
      val edge = node.step!!
      val downstream = if (direction == Direction.FORWARD) i else node.parent
      val upstream = if (direction == Direction.FORWARD) node.parent else i
      if (edge.kind == "partOf") {
        joins.getOrPut(downstream) { HashSet() } += withoutContext(edge.from)
        objects[downstream] = withoutContext(edge.to)
      }
      if (edge.kind == "memberOf") {
        splits.getOrPut(upstream) { HashSet() } += withoutContext(edge.to)
        objects[upstream] = withoutContext(edge.from)
      }
    }
    val out = ArrayList<Sibling>()
    for ((node, onTree) in joins) {
      if ("join" !in flags[node] || pointOf[node] < 0) continue
      val values = program.partsOf(objects.getValue(node)).filter { it.from !in onTree }.map { SiblingValue(it.from, program.fieldOf(it)) }
      if (values.isNotEmpty()) out += Sibling(pointOf[node], "join", values)
    }
    for ((node, onTree) in splits) {
      if ("split" !in flags[node] || pointOf[node] < 0) continue
      val values = program.membersOf(objects.getValue(node)).filter { it.to !in onTree }.map { SiblingValue(it.to, program.fieldOf(it)) }
      if (values.isNotEmpty()) out += Sibling(pointOf[node], "split", values)
    }
    return out.sortedWith(compareBy({ it.point }, { it.kind }))
  }

  /** The node indices of a terminal's path, in data-flow order. */
  fun hopNodes(terminal: Terminal): List<Int> = terminal.segments.flatMap { segments[it].hops }

  companion object {
    /** A node that is several kinds of point takes the first. */
    val POINT_KINDS = listOf("root", "terminal", "branch", "merge", "join", "split")
  }
}

internal enum class Passes {
  NOTHING,
  /** Another terminal of the same kind and [TerminalKey.ref]: the path reaches its own terminal from inside that one, so it ends there instead. */
  SAME_REF,
  STOP,
}
