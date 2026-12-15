package fixture.models

fun collections(first: Item, second: Item, stranger: Item): String {
  val items = listOf(first, second)
  val names = items.filter { it.name.isNotEmpty() }.map { mapped -> mapped.name }
  val found = items.firstOrNull { it.name == "a" }
  sink(found)
  for (each in items) sink(each)
  val byName = items.associateBy { it.name }
  val looked = byName["a"]
  sink(looked)
  val others = listOf(stranger)
  val other = others.first()
  sink(other)
  val (left, right) = first to second
  sink(left)
  sink(right)
  return names.joinToString()
}

fun appended(inner: Item, outsider: Item) {
  val nested = listOf(inner)
  val outer = mutableListOf<List<Item>>()
  outer += nested
  val whole = outer.first()
  sink(whole)
  val flat = mutableListOf<Item>()
  flat += listOf(outsider)
  val joined = flat.first()
  sink(joined)
  val pairs = listOf<Pair<Item, Item>>() + (inner to outsider)
  sink(pairs.first())
}
