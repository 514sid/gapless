# Shuffle

Manage the shuffled order in the host and push assets via `prepareNext`.

**Shuffle, reshuffle every cycle:**

```kotlin
data class Asset(val spec: GaplessAsset, val durationMs: Long)

val all: List<Asset> = listOf(/* ... */)
val shuffled = all.shuffled().toMutableList()
var index = 0
val durations = all.associate { it.spec.id to it.durationMs }

fun nextShuffled(): Asset {
    if (index >= shuffled.size) {
        shuffled.shuffle()
        index = 0
    }
    return shuffled[index++]
}

controller.play(nextShuffled().spec)

lifecycleScope.launch {
    controller.events.collect { event ->
        if (event is GaplessEvent.Started) {
            val next = nextShuffled()
            controller.prepareNext(next.spec)
            val elapsed = System.currentTimeMillis() - event.timestamp
            launch {
                delay((durations[event.asset.id] ?: return@launch) - elapsed)
                controller.play(next.spec)
            }
        }
    }
}
```

**Prevent the last-played asset from appearing first after a reshuffle:**

```kotlin
fun nextShuffled(): Asset {
    if (index >= shuffled.size) {
        val last = shuffled.last()
        shuffled.shuffle()
        if (shuffled.size > 1 && shuffled.first().spec.id == last.spec.id) Collections.swap(shuffled, 0, 1)
        index = 0
    }
    return shuffled[index++]
}
```

Wire it up the same way as above — `prepareNext` + delayed `play`.
