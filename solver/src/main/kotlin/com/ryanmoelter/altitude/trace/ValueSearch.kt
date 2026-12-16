package com.ryanmoelter.altitude.trace

import com.ryanmoelter.altitude.facts.FlowFact
import java.util.PriorityQueue

/** The tracer's cap on a counted number of equal-cost paths. */
const val PATH_COUNT_CAP = 1_000_000L

/**
 * A location and the calls a value path is inside of there: a path that enters a function through
 * one call may not leave it through another.
 * [projected]: the call at which the path stepped from a container into this slot, if it did.
 * [filled]: the call at which the path wrote into this slot, if it did.
 * [held]: what the value is inside of, innermost last, as [Program.held] tracks it.
 */
data class ValueState(
  val location: String,
  val calls: List<String>,
  val projected: String? = null,
  val filled: String? = null,
  val held: List<String> = emptyList(),
) {
  // A search looks each state up several times; caching the hash saves rehashing its lists.
  private val hash = (((location.hashCode() * 31 + calls.hashCode()) * 31 + projected.hashCode()) * 31 + filled.hashCode()) * 31 + held.hashCode()

  override fun hashCode(): Int = hash

  override fun equals(other: Any?): Boolean =
    this === other ||
      (other is ValueState && hash == other.hash && location == other.location && calls == other.calls && projected == other.projected && filled == other.filled && held == other.held)
}

/** The call lists a [ValueState] may hold: [calls] alone when [exact], else any list ending with them. */
data class KnownCalls(val calls: List<String>, val exact: Boolean) {
  val admitsEmpty: Boolean
    get() = calls.isEmpty()

  fun admits(list: List<String>): Boolean = if (exact) list == calls else endsWith(list, calls)

  companion object {
    val ANY = KnownCalls(emptyList(), exact = false)

    private fun endsWith(list: List<String>, suffix: List<String>): Boolean =
      list.size >= suffix.size && suffix.indices.all { list[list.size - suffix.size + it] == suffix[it] }
  }
}

/**
 * Bounds what a search tells apart at one location by [ValueState.held]. A value put into many
 * containers that all flow through one shared function would otherwise copy everything after that
 * function once per container. Past [limit] a state holds nothing, as if no container were known.
 */
private class HeldLimit(private val limit: Int = HELD_LIMIT) {
  private val seen = HashMap<String, HashSet<List<String>>>()

  fun admit(state: ValueState): ValueState {
    if (state.held.isEmpty()) return state
    val stacks = seen.getOrPut(state.location) { HashSet() }
    if (state.held in stacks) return state
    if (stacks.size >= limit) return state.copy(held = emptyList())
    stacks += state.held
    return state
  }
}

internal const val HELD_LIMIT = 4

/**
 * [rank] is the order in which the search first reached [state]. [bound] is [cost] plus an estimate
 * of the rest; among equal bounds the cheaper state goes first, so every equal-cost path into a
 * state is counted before the state is expanded.
 */
private data class Queued(val bound: PathCost, val cost: PathCost, val rank: Int, val state: ValueState) : Comparable<Queued> {
  override fun compareTo(other: Queued): Int {
    bound.compareTo(other.bound).let { if (it != 0) return it }
    cost.compareTo(other.cost).let { if (it != 0) return it }
    return rank.compareTo(other.rank)
  }
}

/** What a value search ends on. */
sealed interface ValueGoal {
  /** Stop at the first settled state at one of [locations], as `trace --value` does. */
  class Locations(val locations: Set<String>) : ValueGoal

  /** Settle every reachable state. */
  data object Everything : ValueGoal
}

/**
 * The search of `trace --value`: cheapest first, and among equal costs the state reached first.
 * Edges are visited in sorted order and nothing iterates a hash table, so the result is the same on
 * every run. [stop] names locations the search settles but does not leave.
 *
 * A state is not expanded when a settled state at the same location, with the same projection and
 * write, reached for less, keeps only the innermost of its calls and containers. Fewer known calls
 * allow every return these allow, and fewer known containers never cost more, so the settled state
 * reaches everything this one does, for less. One reached for the same cost does not cover it: the
 * paths through both would then count only once where they meet again.
 */
class ValueSearch(private val program: Program, private val budget: Int) {
  class Run internal constructor(val start: Set<String>) {
    internal val nodes = HashMap<ValueState, Reached>()

    /** In the order the search settled them. */
    val settled = ArrayList<ValueState>()

    /** The cheapest cost [state] was reached for, or null when it was not. */
    fun cost(state: ValueState): PathCost? = nodes[state]?.cost

    /** How many paths of [cost] reach [state], up to [PATH_COUNT_CAP]. */
    fun count(state: ValueState): Long = nodes.getValue(state).count

    fun isSettled(state: ValueState): Boolean = nodes[state]?.settled == true

    /** The goal state, or with an exhausted budget the cheapest goal state reached so far. */
    var end: ValueState? = null
      internal set

    var exhausted = false
      internal set

    /** The states from a start state to [state], both included. */
    fun statesTo(state: ValueState): List<ValueState> = generateSequence(state) { nodes[it]?.previous }.toList().asReversed()

    fun hopsTo(state: ValueState): List<FlowFact> {
      val hops = ArrayList<FlowFact>()
      var current = nodes[state]
      while (current?.edge != null) {
        hops += current.edge!!
        current = nodes[current.previous!!]
      }
      return hops.asReversed()
    }
  }

  /**
   * [cleanOnly] leaves out states whose path has an any-instance read or a staged hop, through
   * which no path is clean. [rest] estimates what a state's cheapest path on to the goal costs, or
   * is null when it has none; it must never overestimate, nor drop by more than a hop costs from a
   * state to the next. The search then finds a path of the same cost, though among equal-cost
   * paths not always the same one. [settling] sees each state as it settles, when its path and
   * count are final, and ends the search by returning true.
   */
  fun run(
    start: Set<String>,
    goal: ValueGoal,
    stop: (String) -> Boolean = { false },
    rest: ((ValueState) -> PathCost?)? = null,
    cleanOnly: Boolean = false,
    settling: ((Run, ValueState) -> Boolean)? = null,
  ): Run {
    val run = Run(start)
    val goalLocations = (goal as? ValueGoal.Locations)?.locations
    val nodes = run.nodes
    val settled = run.settled
    val settledAt = HashSet<String>()
    val queue = PriorityQueue<Queued>()
    for (location in start.sorted()) {
      val state = ValueState(location, emptyList())
      val rank = nodes.size
      nodes[state] = Reached(PathCost.ZERO, rank, 1, null, null)
      queue += Queued(rest?.invoke(state) ?: PathCost.ZERO, PathCost.ZERO, rank, state)
    }
    var end: ValueState? = null
    var steps = 0
    var reachedAtGoal: ValueState? = null
    val heldLimit = HeldLimit()
    search@ while (queue.isNotEmpty()) {
      val (_, cost, _, current) = queue.poll()
      val node = nodes.getValue(current)
      if (cost != node.cost || node.settled) continue
      if (current.location in settledAt && coveredBySettled(current, cost, nodes)) continue
      node.settled = true
      settledAt += current.location
      settled.add(current)
      if (settling != null && settling(run, current)) break
      if (goalLocations != null && current.location in goalLocations) {
        end = current
        break
      }
      if (current.location !in start && stop(current.location)) continue
      for (step in program.steps(current.location)) {
        if (++steps > budget) break@search
        val edge = step.edge
        val target = step.next(current)?.let(heldLimit::admit) ?: continue
        val known = nodes[target]
        if (known?.settled == true) continue
        val next = cost + step.cost(current.projected, current.held)
        if (cleanOnly && (next.anyInstanceReads > 0 || next.stagedHops > 0)) continue
        val comparison = if (known == null) -1 else next.compareTo(known.cost)
        if (comparison < 0) {
          val bound = if (rest == null) next else next + (rest(target) ?: continue)
          val reached = known ?: Reached(next, nodes.size, 0, null, null).also { nodes[target] = it }
          reached.cost = next
          reached.count = node.count
          reached.previous = current
          reached.edge = edge
          queue += Queued(bound, next, reached.rank, target)
          if (goalLocations != null && edge.to in goalLocations) {
            val held = reachedAtGoal
            if (held == null || next < nodes.getValue(held).cost) reachedAtGoal = target
          }
        } else if (comparison == 0) {
          known!!.count = minOf(known.count + node.count, PATH_COUNT_CAP)
        }
      }
    }
    run.exhausted = end == null && steps > budget
    run.end = if (run.exhausted) reachedAtGoal else end
    return run
  }
}

/**
 * The cheapest cost from any state to one of [goal], from one search backward from the goal over
 * reversed edges, for [ValueSearch.run] to steer by. Its states are a location, the projection and
 * write of the edge into it, and the call lists a state may hold there, as [Program.callsBefore]
 * gives them. They leave out [ValueState.held], so a cost counts no read of another caller's
 * container and may be lower than the real one, never higher. [stop] and [cleanOnly] restrict the
 * paths as they do in [ValueSearch.run]. A state knows at most the innermost [callDepth] calls of a
 * list, which keeps a function's body from being searched once per call into it. Past [cap] states
 * the search stops, and every state it did not settle gets the cost it stopped at.
 */
class CostsToGoal(
  private val program: Program,
  private val goal: Set<String>,
  cap: Int,
  private val stop: (String) -> Boolean = { false },
  private val cleanOnly: Boolean = false,
  private val callDepth: Int = REVERSE_CALL_DEPTH,
) {
  private data class Back(val location: String, val projected: String?, val filled: String?, val calls: KnownCalls)

  private class Queued(val cost: PathCost, val rank: Int, val state: Back) : Comparable<Queued> {
    override fun compareTo(other: Queued): Int = cost.compareTo(other.cost).let { if (it != 0) it else rank.compareTo(other.rank) }
  }

  private val settled = HashMap<Back, PathCost>()
  private val arrivals = HashMap<String, List<Pair<String?, String?>>>()
  private var stoppedAt: PathCost? = null

  private var states = 0

  val truncated: Boolean
    get() = stoppedAt != null

  init {
    val best = HashMap<Back, PathCost>()
    val queue = PriorityQueue<Queued>()
    var pushed = 0
    fun push(state: Back, cost: PathCost) {
      val known = best[state]
      if (known != null && known <= cost) return
      best[state] = cost
      queue += Queued(cost, pushed++, state)
    }
    for (location in goal.sorted()) for ((projected, filled) in arrivalsAt(location)) push(Back(location, projected, filled, KnownCalls.ANY), PathCost.ZERO)
    while (queue.isNotEmpty()) {
      val queued = queue.poll()
      val state = queued.state
      val cost = queued.cost
      if (best[state] != cost || cheapest(state.location, state.projected, state.filled, state.calls) != null) continue
      if (++states > cap) {
        stoppedAt = cost
        break
      }
      settled[state] = cost
      if (state.location !in goal && stop(state.location)) continue
      for (edge in program.valueEdgesInto[state.location].orEmpty()) {
        if (program.projects(edge) != state.projected || program.fills(edge) != state.filled) continue
        for ((projected, filled) in arrivalsAt(edge.from)) {
          val hop = program.hopCost(edge, projected)
          if (cleanOnly && (hop.anyInstanceReads > 0 || hop.stagedHops > 0)) continue
          for (calls in program.callsBefore(edge, projected, filled, state.calls, callDepth)) push(Back(edge.from, projected, filled, calls), cost + hop)
        }
      }
    }
  }

  /** The projections and writes a state at [location] may have: those of the edges into it, and none. */
  private fun arrivalsAt(location: String): List<Pair<String?, String?>> =
    arrivals.getOrPut(location) {
      (listOf<Pair<String?, String?>>(null to null) + program.valueEdgesInto[location].orEmpty().map { program.projects(it) to program.fills(it) }).distinct()
    }

  /** What the cheapest path from [state] to the goal costs at least, or null when there is none. */
  fun rest(state: ValueState): PathCost? = cheapest(state.location, state.projected, state.filled, KnownCalls(state.calls, exact = true)) ?: stoppedAt

  /** The cheapest settled state that admits every list [known] admits. */
  private fun cheapest(location: String, projected: String?, filled: String?, known: KnownCalls): PathCost? {
    val calls = known.calls
    var out = if (known.exact) settled[Back(location, projected, filled, known)] else null
    for (i in 0..calls.size) {
      val cost = settled[Back(location, projected, filled, KnownCalls(calls.subList(i, calls.size), exact = false))] ?: continue
      if (out == null || cost < out) out = cost
    }
    return out
  }
}

private const val REVERSE_CALL_DEPTH = 1

/** A state a search reached: its cheapest cost so far, the order it was first reached in, and the hop into it. */
internal class Reached(var cost: PathCost, val rank: Int, var count: Long, var previous: ValueState?, var edge: FlowFact?) {
  var settled = false
}

private fun coveredBySettled(state: ValueState, cost: PathCost, nodes: Map<ValueState, Reached>): Boolean {
  for (i in 0..state.calls.size) for (j in 0..state.held.size) {
    if (i == 0 && j == 0) continue
    val wider = nodes[state.copy(calls = state.calls.subList(i, state.calls.size), held = state.held.subList(j, state.held.size))] ?: continue
    // A search guided by an estimate can settle the wider state at a higher cost.
    if (wider.settled && wider.cost < cost) return true
  }
  return false
}
