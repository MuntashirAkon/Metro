package code.name.monkey.retromusic.activities.tageditor

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.databinding.ItemTagResultOptionBinding
import code.name.monkey.retromusic.databinding.SheetCoverArtPickerBinding
import code.name.monkey.retromusic.network.AppleSongOption
import com.bumptech.glide.Glide
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors

/**
 * شاشة اختيار أغنية من نتايج بحث Apple Music. بتستخدم نفس layout شاشة اختيار الغلاف.
 * النتيجة بترجع للـ Activity عن طريق FragmentResult (REQUEST_KEY / RESULT_ID / RESULT_COUNTRY).
 */
class TagResultPickerSheet : BottomSheetDialogFragment() {

    companion object {
        const val REQUEST_KEY = "tag_result_picker"
        const val RESULT_ID = "id"
        const val RESULT_COUNTRY = "country"

        private const val ARG_IDS = "ids"
        private const val ARG_COUNTRIES = "countries"
        private const val ARG_TITLES = "titles"
        private const val ARG_ARTISTS = "artists"
        private const val ARG_ALBUMS = "albums"
        private const val ARG_YEARS = "years"
        private const val ARG_THUMBS = "thumbs"
        private const val ARG_SOURCE = "source"
        private const val STATE_SELECTED = "selected"

        fun newInstance(options: List<AppleSongOption>, source: String) = TagResultPickerSheet().apply {
            arguments = Bundle().apply {
                putStringArrayList(ARG_IDS, ArrayList(options.map { it.id }))
                putStringArrayList(ARG_COUNTRIES, ArrayList(options.map { it.country }))
                putStringArrayList(ARG_TITLES, ArrayList(options.map { it.title }))
                putStringArrayList(ARG_ARTISTS, ArrayList(options.map { it.artist }))
                putStringArrayList(ARG_ALBUMS, ArrayList(options.map { it.album }))
                putStringArrayList(ARG_YEARS, ArrayList(options.map { it.year }))
                putStringArrayList(ARG_THUMBS, ArrayList(options.map { it.thumbUrl }))
                putString(ARG_SOURCE, source)
            }
        }
    }

    private var _binding: SheetCoverArtPickerBinding? = null
    private val binding get() = _binding!!

    private var options: List<AppleSongOption> = emptyList()
    private var selected = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = SheetCoverArtPickerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        val ids = args.getStringArrayList(ARG_IDS).orEmpty()
        val countries = args.getStringArrayList(ARG_COUNTRIES).orEmpty()
        val titles = args.getStringArrayList(ARG_TITLES).orEmpty()
        val artists = args.getStringArrayList(ARG_ARTISTS).orEmpty()
        val albums = args.getStringArrayList(ARG_ALBUMS).orEmpty()
        val years = args.getStringArrayList(ARG_YEARS).orEmpty()
        val thumbs = args.getStringArrayList(ARG_THUMBS).orEmpty()
        options = ids.indices.map { i ->
            AppleSongOption(
                id = ids[i],
                country = countries.getOrElse(i) { "us" },
                title = titles.getOrElse(i) { "" },
                artist = artists.getOrElse(i) { "" },
                album = albums.getOrElse(i) { "" },
                year = years.getOrElse(i) { "" },
                thumbUrl = thumbs.getOrElse(i) { "" }
            )
        }
        selected = savedInstanceState?.getInt(STATE_SELECTED, 0)
            ?.coerceIn(0, (options.size - 1).coerceAtLeast(0)) ?: 0

        binding.title.setText(R.string.tag_picker_title)
        binding.optionsCount.text = getString(R.string.tag_picker_results, options.size)
        binding.sourceLabel.text = getString(R.string.cover_picker_from, args.getString(ARG_SOURCE).orEmpty())
        binding.useButton.setText(R.string.tag_picker_use)

        binding.list.layoutManager = LinearLayoutManager(requireContext())
        binding.list.adapter = ResultsAdapter(options, selected) { selected = it }

        binding.cancelButton.setOnClickListener { dismiss() }
        binding.useButton.setOnClickListener {
            options.getOrNull(selected)?.let {
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    Bundle().apply {
                        putString(RESULT_ID, it.id)
                        putString(RESULT_COUNTRY, it.country)
                    }
                )
            }
            dismiss()
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SELECTED, selected)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class ResultsAdapter(
        private val options: List<AppleSongOption>,
        private var selected: Int,
        private val onSelect: (Int) -> Unit
    ) : RecyclerView.Adapter<ResultsAdapter.VH>() {

        class VH(val b: ItemTagResultOptionBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemTagResultOptionBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = options.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val o = options[position]
            val b = holder.b
            if (o.thumbUrl.isNotEmpty()) {
                Glide.with(b.image).load(o.thumbUrl).centerCrop().into(b.image)
            } else {
                b.image.setImageDrawable(null)
            }
            b.titleText.text = o.title
            b.artistText.text = o.artist
            b.metaText.text = listOf(o.album, o.year).filter { it.isNotBlank() }.joinToString(" · ")

            val isSelected = position == selected
            b.selectedBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
            b.card.strokeWidth = if (isSelected) (3 * b.root.resources.displayMetrics.density).toInt() else 0
            b.card.strokeColor = MaterialColors.getColor(
                b.card, com.google.android.material.R.attr.colorPrimaryContainer
            )

            b.root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || pos == selected) return@setOnClickListener
                val old = selected
                selected = pos
                onSelect(pos)
                notifyItemChanged(old)
                notifyItemChanged(pos)
            }
        }
    }
}
