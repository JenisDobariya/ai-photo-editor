package com.photo_editor.my_photo_editor

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.photo_editor.my_photo_editor.databinding.ActivityPeopleBinding
import com.photo_editor.my_photo_editor.repository.PeopleRepository
import com.photo_editor.my_photo_editor.ui.FoldersFragment
import com.photo_editor.my_photo_editor.utils.AnalyticsManager
import com.photo_editor.my_photo_editor.utils.PERSON_CELL_DP
import com.photo_editor.my_photo_editor.utils.adaptiveColumns
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Every person found by on-device face grouping ("See all" from the Albums tab). */
class PeopleActivity : BaseActivity() {

    private lateinit var binding: ActivityPeopleBinding
    private lateinit var adapter: FoldersFragment.PeopleAdapter

    override fun getScreenTag(): String = "People"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPeopleBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBackHeader.setOnClickListener {
            AnalyticsManager.logEvent("People_btnBackHeader_click")
            finish()
        }

        adapter = FoldersFragment.PeopleAdapter(
            onClick = { person, title ->
                AnalyticsManager.logEvent("People_person_click")
                openPerson(this, person, title)
            },
            fillWidth = true
        )
        binding.peopleRecycler.layoutManager = GridLayoutManager(this, adaptiveColumns(4, PERSON_CELL_DP))
        binding.peopleRecycler.adapter = adapter

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(PeopleRepository.people, PeopleRepository.progress) { people, progress -> people to progress }
                    .collect { (people, progress) ->
                        adapter.submit(people)
                        binding.headerSubtitle.text = when {
                            progress.running && progress.total > 0 -> "Finding people ${progress.done}/${progress.total}"
                            people.size == 1 -> "1 person"
                            else -> "${people.size} people"
                        }
                        binding.emptyText.isVisible = people.isEmpty()
                    }
            }
        }
    }

    companion object {
        /** Opens one person's photos in the album screen (used by the Albums row and this screen). */
        fun openPerson(context: Context, person: PeopleRepository.Person, title: String) {
            context.startActivity(
                Intent(context, AlbumDetailActivity::class.java)
                    .putExtra("ALBUM_NAME", title)
                    .putStringArrayListExtra(
                        PhotoDetailActivity.EXTRA_URI_LIST,
                        PhotoDetailActivity.cappedUriList(person.uris.map { it.toString() })
                    )
            )
        }
    }
}
