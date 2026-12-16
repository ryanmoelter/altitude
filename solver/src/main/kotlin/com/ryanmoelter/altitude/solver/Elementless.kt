package com.ryanmoelter.altitude.solver

import com.ryanmoelter.altitude.facts.DeclFact
import com.ryanmoelter.altitude.facts.Facts

private const val ANY = "class:kotlin/Any"

/**
 * Which objects can hold no element a model reads, by the type of the expression that created
 * them. A model's element port takes a library container, stream or holder, so an object whose
 * type rules that out never meets the port at run time, though a merge in the flow graph may
 * bring it there.
 *
 * A source class holds no element when each of its supertypes is `Any`, a source class that holds
 * none, or a library class in [library], and no type in its own text outside its members failed to
 * resolve, since the facts leave out a supertype that did not. A static type also needs every
 * subclass to hold none; an object creation names its class exactly.
 */
internal class Elementless(facts: Facts, private val decls: Map<String, DeclFact>, private val library: Set<String>) {
  private val nodes = facts.nodes.associateBy { it.id }
  private val supers = facts.supertypes.groupBy({ it.cls }, { it.sup })
  private val subs = facts.supertypes.groupBy({ it.sup }, { it.cls })
  private val byName: Map<String, String> =
    (decls.keys.filter(::isSource) + library)
      .associateBy { it.removePrefix("class:").replace('/', '.') }
  private val members = decls.values.groupBy { it.owner }
  private val unresolvedTypes = facts.unresolved.filter { it.kind == "type" }.groupBy { it.at.substringBefore(':') }
  private val own = HashMap<String, Boolean>()
  private val family = HashMap<String, Boolean>()

  /** Whether the object created at [root] holds no element. */
  fun holdsNone(root: String): Boolean {
    val id = withoutContext(root)
    if (id.endsWith(THIS_SUFFIX)) {
      val holder = id.removeSuffix(THIS_SUFFIX)
      val decl = decls[holder] ?: return false
      // A singleton named as a value and `this@C` name the class itself; a member's `this` names its owner.
      return withSubclasses(if (decl.kind in CLASS_KINDS) holder else decl.owner ?: return false)
    }
    val node = nodes[id] ?: return false
    val target = node.target
    if (node.kind == "objectCreation" && target != null && (target in library || isSource(target))) return exactly(target)
    val type = node.type?.let(::className) ?: return false
    return withSubclasses(byName[type] ?: return false)
  }

  private fun className(type: String): String = type.substringBefore('<').trimEnd('?', '!')

  private fun isSource(cls: String) = decls[cls]?.let { it.kind in CLASS_KINDS && it.file != null && cls.startsWith("class:") } == true

  private fun exactly(cls: String): Boolean {
    if (cls in library) return true
    own[cls]?.let { return it }
    own[cls] = false
    val result = isSource(cls) && !hasUnresolvedType(cls) && supers[cls].orEmpty().all { it == ANY || it in library || exactly(it) }
    own[cls] = result
    return result
  }

  private fun hasUnresolvedType(cls: String): Boolean {
    val decl = decls.getValue(cls)
    // An implicit constructor spans the whole class.
    val inner = members[cls].orEmpty().filter { it.span != decl.span }
    return unresolvedTypes[decl.file].orEmpty().any { contains(decl, it.at) && inner.none { member -> contains(member, it.at) } }
  }

  private fun withSubclasses(cls: String): Boolean {
    if (cls in library) return true
    family[cls]?.let { return it }
    family[cls] = false
    val result = exactly(cls) && subs[cls].orEmpty().all(::withSubclasses)
    family[cls] = result
    return result
  }

  private companion object {
    const val THIS_SUFFIX = "#<this>"
    val CLASS_KINDS = setOf("class", "object", "interface")
  }
}
