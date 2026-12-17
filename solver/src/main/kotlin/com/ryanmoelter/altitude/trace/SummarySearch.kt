package com.ryanmoelter.altitude.trace

import com.ryanmoelter.altitude.facts.FlowFact
import com.ryanmoelter.altitude.trace.Program.CallMove
import java.util.PriorityQueue

/** An edge out of a fact: what it does to the calls, the fact it leads to and what it costs. */
internal class Move(val step: Program.Step, val kind: CallMove, val target: Int, val cost: PathCost, val entry: Int)

/**
 * Value states without their calls, numbered, with the edges out of each worked out once. A fact
 * leads to the same facts whatever calls a path holds; only whether it may return depends on them.
 */
internal class FactTable(private val program: Program, val held: HeldPolicy = HeldPolicy(program)) {
  val facts = ArrayList<ValueState>()
  private val ids = HashMap<ValueState, Int>()
  private val moves = ArrayList<Array<Move>?>()
  val entries = ArrayList<String>()
  private val entryIds = HashMap<String, Int>()

  /** Set once every search that will read the table has had its facts added, so threads can share it. */
  var frozen = false

  fun id(state: ValueState): Int =
    ids.getOrPut(state) {
      check(!frozen) { "a frozen fact table met a new fact" }
      facts += state
      moves += null
      facts.size - 1
    }

  fun location(fact: Int): String = facts[fact].location

  fun idOrNull(state: ValueState): Int? = ids[state]

  fun moves(fact: Int): Array<Move> {
    moves[fact]?.let { return it }
    check(!frozen) { "a frozen fact table met a fact it never expanded" }
    val state = facts[fact]
    val out = ArrayList<Move>()
    for (step in program.steps(state.location)) {
      val kind = step.callMove(state.projected, state.filled)
      if (kind == CallMove.BLOCK) continue
      val entry = if (kind == CallMove.ENTER || kind == CallMove.ENTER_FRESH) entryId(step.enteredCall!!) else -1
      val next = step.nextFact(state)
      val admitted = held.admit(next)
      out += Move(step, kind, id(admitted), step.cost(state.projected, state.held) + held.charge(next, admitted), entry)
    }
    return out.toTypedArray().also { moves[fact] = it }
  }

  private fun entryId(entry: String): Int =
    entryIds.getOrPut(entry) {
      entries += entry
      entries.size - 1
    }
}

/**
 * The locations at which a state holds no container: those that more than [limit] held lists reach
 * from anywhere in the program, each location starting out holding nothing. Unlike a limit on the
 * lists one search has seen so far, it does not depend on the order a search reaches them in, so
 * every root's search can share what another worked out. It is found by rounds: each round finds
 * the lists every location takes with the locations found so far holding nothing, and adds those
 * that see more than [limit], until a round adds none.
 */
internal class HeldPolicy(program: Program, limit: Int = HELD_LIMIT) {
  val many: Set<String>

  init {
    val locations = HashSet<String>()
    for ((from, edges) in program.valueEdges) {
      locations += from
      for (edge in edges) locations += edge.to
    }
    val order = locations.sorted()
    val found = HashSet<String>()
    while (true) {
      val lists = HashMap<String, HashSet<List<String>>>()
      val over = HashSet<String>()
      val queue = ArrayDeque<Pair<String, List<String>>>()
      for (location in order) {
        lists[location] = hashSetOf(emptyList())
        queue += location to emptyList()
      }
      while (queue.isNotEmpty()) {
        val (location, held) = queue.removeFirst()
        for (step in program.steps(location)) {
          val to = step.edge.to
          val next = if (to in found) emptyList() else step.held(held)
          if (to in over) continue
          val seen = lists.getValue(to)
          if (!seen.add(next)) continue
          if (seen.size > limit + 1) {
            over += to
            continue
          }
          queue += to to next
        }
      }
      if (over.isEmpty()) break
      found += over
    }
    many = found
  }

  fun admit(state: ValueState): ValueState = if (state.held.isNotEmpty() && state.location in many) state.copy(held = emptyList()) else state

  /** Under a debug switch, a read of a guessed container when [admit] took [before]'s held lists away. */
  fun charge(before: ValueState, after: ValueState): PathCost = if (CHARGE_STRIPPED && before !== after) STRIPPED_COST else PathCost.ZERO

  private companion object {
    val CHARGE_STRIPPED = System.getProperty("altitude.heldStripCost") == "true"
    val STRIPPED_COST = PathCost(1, 0, 0, 0, 0)
  }
}

/** A way out of a frame: to a fact, or into another frame. [from] is the fact in the frame the [move] leaves. */
internal class Out(val target: Int, val cost: PathCost, val count: Long, val from: Int, val move: Move)

/**
 * A fact a frame reaches from its start with no call left open. [callee] and [exit] say it was
 * reached through a call from [prev]: into the callee by [move], out of it by [exit].
 */
internal class Item(var cost: PathCost, var count: Long, val rank: Int) {
  var settled = false
  var prev = -1
  var move: Move? = null
  var callee: Frame? = null
  var exit: Out? = null
}

internal class Caller(val frame: Frame, val fact: Int, val move: Move, val cost: PathCost, val count: Long)

/**
 * Everything a path does inside one call, from the fact it enters at to where it leaves: [exits]
 * return out of [entry], [escapes] forget the calls, [fresh] enter a call from a run whose calls are
 * not known, and [nested] enter a call the path may stay inside of. Costs count from [start].
 */
internal class Frame(val id: Int, val entry: Int, val start: Int) {
  val items = HashMap<Int, Item>()
  val exits = ArrayList<Out>()
  val escapes = ArrayList<Out>()
  val fresh = ArrayList<Out>()
  val nested = ArrayList<Out>()
  internal val callers = ArrayList<Caller>()

  /** Facts at a stop, settled but not left. */
  val stopped = ArrayList<Int>()

  /** Facts at a location [Summaries] was asked to note, in the order they settled. */
  val visits = ArrayList<Int>()
}

/**
 * The frames every root's search shares: for a call entered at a fact, the cheapest cost from there
 * to each fact inside the call and to each way out of it. Frames are worked out cheapest first
 * across all of them, so a call inside a frame takes the callee's ways out at their final cost.
 * [stop] and [cleanOnly] restrict paths as they do in [ValueSearch.run]; [visit] names the locations
 * a frame lists in [Frame.visits].
 */
internal class Summaries(
  val table: FactTable,
  private val stop: ((String) -> Boolean)?,
  val cleanOnly: Boolean,
  private val visit: (String) -> Boolean,
) {
  val frames = ArrayList<Frame>()
  private val frameIds = HashMap<Long, Int>()
  private val queue = PriorityQueue<Pending>()
  private var ranks = 0
  private val costs = HashMap<PathCost, PathCost>()
  var itemCount = 0L
    private set

  private class Pending(val cost: PathCost, val rank: Int, val frame: Frame, val fact: Int) : Comparable<Pending> {
    override fun compareTo(other: Pending): Int = cost.compareTo(other.cost).let { if (it != 0) it else rank.compareTo(other.rank) }
  }

  fun allows(move: Move): Boolean = !cleanOnly || (move.cost.anyInstanceReads == 0 && move.cost.stagedHops == 0)

  fun isStop(location: String): Boolean = stop?.invoke(location) == true

  fun frame(entry: Int, start: Int): Frame {
    val key = (entry.toLong() shl 32) or start.toLong()
    frameIds[key]?.let { return frames[it] }
    check(!table.frozen) { "closed summaries met a new frame" }
    val frame = Frame(frames.size, entry, start)
    frames += frame
    frameIds[key] = frame.id
    relax(frame, start, PathCost.ZERO, 1, -1, null, null, null)
    return frame
  }

  /** Settles every item still queued, so every frame made so far is final. */
  fun complete() {
    while (queue.isNotEmpty()) {
      val pending = queue.poll()
      val item = pending.frame.items.getValue(pending.fact)
      if (item.settled || item.cost != pending.cost) continue
      settle(pending.frame, pending.fact, item)
    }
  }

  /**
   * Makes every frame and fact a run from any of [starts] can reach, whatever its stops: a stop
   * here or in a run only ever leaves out part of what this reaches.
   */
  fun close(starts: Collection<String>) {
    val pending = ArrayDeque<Int>()
    val seen = HashSet<Int>()
    val entered = ArrayDeque<Frame>()
    val seenFrames = HashSet<Int>()
    fun reach(fact: Int) {
      if (seen.add(fact)) pending += fact
    }
    fun enter(frame: Frame) {
      if (seenFrames.add(frame.id)) entered += frame
    }
    for (location in starts.sorted()) reach(table.id(ValueState(location, emptyList())))
    while (pending.isNotEmpty() || entered.isNotEmpty()) {
      while (pending.isNotEmpty()) {
        for (move in table.moves(pending.removeFirst())) {
          if (!allows(move)) continue
          when (move.kind) {
            CallMove.ENTER, CallMove.ENTER_FRESH -> enter(frame(move.entry, move.target))
            CallMove.BLOCK -> {}
            else -> reach(move.target)
          }
        }
      }
      complete()
      while (entered.isNotEmpty()) {
        val frame = entered.removeFirst()
        for (out in frame.exits) reach(out.target)
        for (out in frame.escapes) reach(out.target)
        for (out in frame.fresh) enter(frames[out.target])
        for (out in frame.nested) enter(frames[out.target])
        for (fact in frame.stopped) for (move in table.moves(fact)) if (allows(move) && move.kind == CallMove.FORGET) reach(move.target)
      }
    }
  }

  private fun settle(frame: Frame, fact: Int, item: Item) {
    item.settled = true
    val location = table.location(fact)
    if (visit(location)) frame.visits += fact
    if (isStop(location)) {
      frame.stopped += fact
      return
    }
    for (move in table.moves(fact)) {
      if (!allows(move)) continue
      val next = shared(item.cost + move.cost)
      when (move.kind) {
        CallMove.KEEP -> relax(frame, move.target, next, item.count, fact, move, null, null)
        CallMove.FORGET -> frame.escapes += Out(move.target, next, item.count, fact, move)
        CallMove.RETURN ->
          if (move.step.returnsFrom(table.entries[frame.entry])) {
            val exit = Out(move.target, next, item.count, fact, move)
            frame.exits += exit
            for (caller in frame.callers) relax(caller.frame, exit.target, caller.cost + next, times(caller.count, item.count), caller.fact, caller.move, frame, exit)
          }
        CallMove.ENTER -> {
          val callee = frame(move.entry, move.target)
          frame.nested += Out(callee.id, next, item.count, fact, move)
          callee.callers += Caller(frame, fact, move, next, item.count)
          for (exit in callee.exits.toList()) relax(frame, exit.target, next + exit.cost, times(item.count, exit.count), fact, move, callee, exit)
        }
        CallMove.ENTER_FRESH -> frame.fresh += Out(frame(move.entry, move.target).id, next, item.count, fact, move)
        CallMove.BLOCK -> {}
      }
    }
  }

  private fun relax(frame: Frame, fact: Int, cost: PathCost, count: Long, prev: Int, move: Move?, callee: Frame?, exit: Out?) {
    val known = frame.items[fact]
    if (known != null) {
      val comparison = cost.compareTo(known.cost)
      if (comparison > 0) return
      check(!known.settled) { "frame ${frame.id} reached a settled fact again" }
      if (comparison == 0) {
        known.count = minOf(known.count + count, PATH_COUNT_CAP)
        return
      }
    }
    val item = known ?: Item(cost, count, ranks++).also {
      frame.items[fact] = it
      itemCount++
      if (DEBUG && itemCount % 1_000_000 == 0L) debugStats()
    }
    item.cost = shared(cost)
    item.count = count
    item.prev = prev
    item.move = move
    item.callee = callee
    item.exit = exit
    queue += Pending(cost, item.rank, frame, fact)
  }

  /** Millions of items and ways out share few distinct costs. */
  private fun shared(cost: PathCost): PathCost = costs.getOrPut(cost) { cost }

  fun debugStats() {
    val heldFacts = table.facts.count { it.held.isNotEmpty() }
    val big = frames.sortedByDescending { it.items.size }.take(5).joinToString { "${it.items.size}@" + table.facts[it.start].location.takeLast(30) + "/" + table.facts[it.start].held.size }
    val perEntry = frames.groupingBy { it.entry }.eachCount().values.sortedDescending().take(5)
    val heldStarts = frames.count { table.facts[it.start].held.isNotEmpty() }
    System.err.println("SUMMARY items=$itemCount costs=${costs.size} frames=${frames.size} heldStarts=$heldStarts facts=${table.facts.size} heldFacts=$heldFacts queue=${queue.size} big=[$big] framesPerEntry=$perEntry")
  }

  /** The hops from [frame]'s start to [fact], appended to [out] last hop first. */
  fun hopsBackward(frame: Frame, fact: Int, out: MutableList<FlowFact>) {
    var current = fact
    while (current != frame.start) {
      val item = frame.items.getValue(current)
      val callee = item.callee
      if (callee != null) {
        val exit = item.exit!!
        out += exit.move.step.edge
        hopsBackward(callee, exit.from, out)
      }
      out += item.move!!.step.edge
      current = item.prev
    }
  }
}

internal val DEBUG = System.getProperty("altitude.summaryDebug") == "true"

internal fun times(a: Long, b: Long): Long = minOf(a * b, PATH_COUNT_CAP)

/**
 * One root's search over [Summaries]: the facts it reaches with no known call, and the frames it
 * enters from there ([ENTERED], whose exits return to a run with no known call) or from inside a
 * frame ([NESTED], whose exits the enclosing frame already took). A path that leaves a call returns
 * to the call it entered by, however deep, and one that forgot its calls may return to any.
 * [stop] restricts paths as in [ValueSearch.run]; root locations are never stops.
 */
internal class SummaryRun(private val summaries: Summaries, val root: Set<String>, private val stop: ((String) -> Boolean)?) {
  class Node(var cost: PathCost, var count: Long, val rank: Int) {
    var settled = false
    var prev = -1L
    var via: Any? = null
  }

  /** A fact the search reached at a noted location: at an unknown-calls node, or inside a frame node. */
  class Arrival(val cost: PathCost, val count: Long, val node: Long, val fact: Int, val order: Long)

  private val table = summaries.table
  val nodes = HashMap<Long, Node>()
  private val queue = PriorityQueue<Queued>()
  val settledNodes = ArrayList<Long>()

  /** A frame left a stop that this root does not stop at in a way only another search could follow. */
  var needsFallback = false
    private set

  private class Queued(val cost: PathCost, val rank: Int, val key: Long) : Comparable<Queued> {
    override fun compareTo(other: Queued): Int = cost.compareTo(other.cost).let { if (it != 0) it else rank.compareTo(other.rank) }
  }

  fun run(): SummaryRun {
    for (location in root.sorted()) {
      val key = key(UNKNOWN, table.id(ValueState(location, emptyList())))
      if (key !in nodes) {
        nodes[key] = Node(PathCost.ZERO, 1, nodes.size)
        queue += Queued(PathCost.ZERO, nodes.size - 1, key)
      }
    }
    while (queue.isNotEmpty()) {
      val queued = queue.poll()
      val node = nodes.getValue(queued.key)
      if (node.settled || node.cost != queued.cost) continue
      node.settled = true
      settledNodes += queued.key
      val id = (queued.key and 0xffffffffL).toInt()
      when (kindOf(queued.key)) {
        UNKNOWN -> expandFact(queued.key, node, id)
        else -> expandFrame(queued.key, node, summaries.frames[id], kindOf(queued.key) == ENTERED)
      }
    }
    return this
  }

  private fun entered(entry: Int, start: Int): Long = key(ENTERED, summaries.frame(entry, start).id)

  private fun isStop(location: String): Boolean = stop != null && location !in root && stop.invoke(location)

  private fun expandFact(key: Long, node: Node, fact: Int) {
    if (isStop(table.location(fact))) return
    for (move in table.moves(fact)) {
      if (!summaries.allows(move)) continue
      val next = node.cost + move.cost
      when (move.kind) {
        CallMove.ENTER, CallMove.ENTER_FRESH -> relax(entered(move.entry, move.target), next, node.count, key, move)
        CallMove.BLOCK -> {}
        else -> relax(key(UNKNOWN, move.target), next, node.count, key, move)
      }
    }
  }

  private fun expandFrame(key: Long, node: Node, frame: Frame, entered: Boolean) {
    summaries.complete()
    if (entered) for (out in frame.exits) relax(key(UNKNOWN, out.target), node.cost + out.cost, times(node.count, out.count), key, out)
    for (out in frame.escapes) relax(key(UNKNOWN, out.target), node.cost + out.cost, times(node.count, out.count), key, out)
    for (out in frame.fresh) {
      val callee = summaries.frames[out.target]
      relax(entered(callee.entry, callee.start), node.cost + out.cost, times(node.count, out.count), key, out)
    }
    for (out in frame.nested) relax(key(NESTED, out.target), node.cost + out.cost, times(node.count, out.count), key, out)
    for (fact in frame.stopped) {
      if (isStop(table.location(fact))) continue
      val item = frame.items.getValue(fact)
      for (move in table.moves(fact)) {
        if (!summaries.allows(move)) continue
        if (move.kind != CallMove.FORGET) {
          needsFallback = true
          continue
        }
        relax(key(UNKNOWN, move.target), node.cost + item.cost + move.cost, times(node.count, item.count), key, Out(move.target, item.cost + move.cost, item.count, fact, move))
      }
    }
  }

  private fun relax(key: Long, cost: PathCost, count: Long, prev: Long, via: Any) {
    val known = nodes[key]
    if (known != null) {
      if (known.settled) return
      val comparison = cost.compareTo(known.cost)
      if (comparison > 0) return
      if (comparison == 0) {
        known.count = minOf(known.count + count, PATH_COUNT_CAP)
        return
      }
    }
    val node = known ?: Node(cost, count, nodes.size).also { nodes[key] = it }
    node.cost = cost
    node.count = count
    node.prev = prev
    node.via = via
    queue += Queued(cost, node.rank, key)
  }

  /** Every fact the search reached at a location [Summaries] notes, in no particular order. */
  /**
   * Whether a strictly cheaper unknown-calls node holds [arrival]'s fact, or that fact with fewer
   * held lists. Such an arrival reaches nothing the cheaper node does not, so the tree never weighs it.
   */
  fun covered(arrival: Arrival): Boolean {
    val state = table.facts[arrival.fact]
    for (j in 0..state.held.size) {
      if (j == 0 && kindOf(arrival.node) == UNKNOWN) continue
      val wider = table.idOrNull(state.copy(held = state.held.subList(j, state.held.size))) ?: continue
      val node = nodes[key(UNKNOWN, wider)] ?: continue
      if (node.settled && node.cost < arrival.cost) return true
    }
    return false
  }

  fun arrivals(noted: (String) -> Boolean): List<Arrival> {
    val out = ArrayList<Arrival>()
    for (key in settledNodes) {
      val node = nodes.getValue(key)
      val id = (key and 0xffffffffL).toInt()
      if (kindOf(key) == UNKNOWN) {
        if (noted(table.location(id))) out += Arrival(node.cost, node.count, key, id, node.rank.toLong() shl 32)
        continue
      }
      val frame = summaries.frames[id]
      for (fact in frame.visits) {
        val item = frame.items.getValue(fact)
        out += Arrival(node.cost + item.cost, times(node.count, item.count), key, fact, (node.rank.toLong() shl 32) or item.rank.toLong())
      }
    }
    return out
  }

  /**
   * The stop terminals [arrival]'s path passes before its last state, as [path] would build it,
   * worked out from memos along the back-pointers rather than by building the path.
   */
  fun stopsBefore(arrival: Arrival, stops: StopMemo): Stops? {
    val node = arrival.node
    if (kindOf(node) == UNKNOWN) return stops.beforeNode(node)
    val frame = summaries.frames[(node and 0xffffffffL).toInt()]
    if (arrival.fact == frame.start) return stops.beforeNode(node)
    return Stops.merge(stops.throughNode(node), stops.beforeItem(frame, arrival.fact))
  }

  /** One root's memo of [Stops] along the back-pointers of its run and the frames it uses. */
  inner class StopMemo(private val stopKey: (String) -> TerminalKey?) {
    private val keys = HashMap<String, Any>()
    private val nodeMemo = HashMap<Long, Any>()
    private val itemMemo = HashMap<Long, Any>()

    private fun keyAt(fact: Int): TerminalKey? {
      val location = table.location(fact)
      return keys.getOrPut(location) { stopKey(location) ?: NONE }.takeUnless { it === NONE } as TerminalKey?
    }

    private fun factOf(node: Long): Int {
      val id = (node and 0xffffffffL).toInt()
      return if (kindOf(node) == UNKNOWN) id else summaries.frames[id].start
    }

    fun throughNode(node: Long): Stops? = Stops.plus(beforeNode(node), keyAt(factOf(node)))

    fun beforeNode(node: Long): Stops? {
      nodeMemo[node]?.let { return it.takeUnless { it === NONE } as Stops? }
      val n = nodes.getValue(node)
      val out =
        when (val via = n.via) {
          null -> null
          is Move -> throughNode(n.prev)
          is Out -> Stops.merge(throughNode(n.prev), throughItem(summaries.frames[(n.prev and 0xffffffffL).toInt()], via.from))
          else -> error("unknown hop $via")
        }
      nodeMemo[node] = out ?: NONE
      return out
    }

    private fun throughItem(frame: Frame, fact: Int): Stops? = if (fact == frame.start) null else Stops.plus(beforeItem(frame, fact), keyAt(fact))

    fun beforeItem(frame: Frame, fact: Int): Stops? {
      if (fact == frame.start) return null
      val memo = (frame.id.toLong() shl 32) or fact.toLong()
      itemMemo[memo]?.let { return it.takeUnless { it === NONE } as Stops? }
      val item = frame.items.getValue(fact)
      var out = throughItem(frame, item.prev)
      val callee = item.callee
      if (callee != null) out = Stops.merge(Stops.plus(out, keyAt(callee.start)), throughItem(callee, item.exit!!.from))
      itemMemo[memo] = out ?: NONE
      return out
    }
  }

  class Path(val start: String, val hops: List<FlowFact>)

  fun path(arrival: Arrival): Path {
    val backward = ArrayList<FlowFact>()
    var key = arrival.node
    if (kindOf(key) != UNKNOWN) summaries.hopsBackward(summaries.frames[(key and 0xffffffffL).toInt()], arrival.fact, backward)
    while (true) {
      val node = nodes.getValue(key)
      val via = node.via ?: break
      when (via) {
        is Move -> backward += via.step.edge
        is Out -> {
          backward += via.move.step.edge
          summaries.hopsBackward(summaries.frames[(node.prev and 0xffffffffL).toInt()], via.from, backward)
        }
      }
      key = node.prev
    }
    return Path(table.location((key and 0xffffffffL).toInt()), backward.asReversed())
  }

  companion object {
    const val UNKNOWN = 0
    const val ENTERED = 1
    const val NESTED = 2

    fun key(kind: Int, id: Int): Long = (kind.toLong() shl 32) or id.toLong()

    fun kindOf(key: Long): Int = (key ushr 32).toInt()
  }
}

/**
 * The states along [hops] from [start], with every call the path is inside of, and what the path
 * costs; null when a hop returns to a call the path did not enter, or may not be taken.
 */
internal fun replay(program: Program, start: String, hops: List<FlowFact>, held: HeldPolicy?): Pair<List<ValueState>, PathCost>? {
  var state = ValueState(start, emptyList())
  val states = arrayListOf(state)
  var cost = PathCost.ZERO
  for (hop in hops) {
    val step = program.steps(state.location).firstOrNull { it.edge == hop } ?: return null
    val calls =
      when (step.callMove(state.projected, state.filled)) {
        CallMove.BLOCK -> return null
        CallMove.FORGET -> emptyList()
        CallMove.KEEP -> state.calls
        CallMove.ENTER -> state.calls + step.enteredCall!!
        CallMove.ENTER_FRESH -> listOf(step.enteredCall!!)
        CallMove.RETURN -> {
          val innermost = state.calls.lastOrNull()
          if (innermost == null) state.calls else if (step.returnsFrom(innermost)) state.calls.dropLast(1) else return null
        }
      }
    cost += step.cost(state.projected, state.held)
    val next = step.nextFact(state).copy(calls = calls)
    val admitted = held?.admit(next) ?: next
    if (held != null) cost += held.charge(next, admitted)
    state = admitted
    states += state
  }
  return states to cost
}

object ReplayAccess {
  fun replay(program: Program, start: String, hops: List<FlowFact>): Pair<List<ValueState>, PathCost>? = com.ryanmoelter.altitude.trace.replay(program, start, hops, null)
}

private val NONE = Any()

/**
 * The stop terminals a path passes, kept only as far as deciding [Passes] for any terminal needs:
 * up to two keys of one kind and ref, or [mixed] once two kinds or refs appear.
 */
internal class Stops private constructor(val first: TerminalKey, val second: TerminalKey?, val mixed: Boolean) {
  fun passes(own: TerminalKey): Passes =
    when {
      mixed || first.kind != own.kind || first.ref != own.ref -> Passes.STOP
      first != own || (second != null && second != own) -> Passes.SAME_REF
      else -> Passes.NOTHING
    }

  companion object {
    fun plus(stops: Stops?, key: TerminalKey?): Stops? =
      when {
        key == null -> stops
        stops == null -> Stops(key, null, false)
        stops.mixed || key == stops.first || key == stops.second || stops.second != null && key.kind == stops.first.kind && key.ref == stops.first.ref -> stops
        key.kind != stops.first.kind || key.ref != stops.first.ref -> Stops(stops.first, null, true)
        else -> Stops(stops.first, key, false)
      }

    fun merge(a: Stops?, b: Stops?): Stops? =
      when {
        b == null -> a
        b.mixed -> b
        else -> plus(plus(a, b.first), b.second)
      }
  }
}
