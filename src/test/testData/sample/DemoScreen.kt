package com.perfcompanion.demo

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable

// Open this in the sandbox IDE (./gradlew runIde) inside any Kotlin project, place the
// caret inside DemoShowRow, right-click -> Analyze Composable Performance.
// Each issue below should produce one finding:

data class Show(val id: String, val title: String, val rating: Double)

class CatalogApi {
    fun fetchTrending(): List<Show> = emptyList()
}

@Composable
fun DemoShowRow(shows: List<Show>) { // 1: UNSTABLE_PARAMETER - raw List<Show>
    val trending = CatalogApi().fetchTrending() // 2: SIDE_EFFECT_OUTSIDE_HANDLER - direct call, not in LaunchedEffect

    val sorted = shows.sortedByDescending { it.rating } // 3: UNMEMOIZED_COMPUTATION - not wrapped in remember

    LazyColumn {
        items(sorted) { show -> // 4: MISSING_LIST_KEY - no key = { ... }
            DemoShowCard(show)
        }
    }
}

@Composable
fun DemoShowCard(show: Show) {
    // leaf composable, nothing to flag
}
