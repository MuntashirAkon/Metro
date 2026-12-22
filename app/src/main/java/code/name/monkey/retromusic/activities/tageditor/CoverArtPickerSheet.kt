package code.name.monkey.retromusic.activities.tageditor

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import code.name.monkey.retromusic.R
import code.name.monkey.retromusic.databinding.ItemCoverArtOptionBinding
import code.name.monkey.retromusic.databinding.SheetCoverArtPickerBinding
import code.name.monkey.retromusic.network.CoverOption
import com.bumptech.glide.Glide
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors

/**
 * شاشة اختيار الغلاف. النتيجة بترجع للـ Activity عن طريق FragmentResult
 * (REQUEST_KEY / RESULT_URL) عشان تفضل شغالة حتى لو الشاشة اتعمل لها recreate.
 */
class CoverArtPickerSheet : BottomSheetDialogFragment() {

    companion object {
        const val REQUEST_KEY = "cover_art_picker"
        const val RESULT_URL = "url"

        private const val ARG_THUMBS = "thumbs"
        private const val ARG_FULLS = "fulls"
        private const val ARG_SIZES = "sizes"
        private const val ARG_EDITIONS = "editions"
        private const val ARG_SOURCE = "source"
        private const val STATE_SELECTED = "selected"

        fun newInstance(options: List<CoverOption>, source: String) = CoverArtPickerSheet().apply {
            arguments = Bundle().apply {
                putStringArrayList(ARG_THUMBS, ArrayList(options.map { it.thumbUrl }))
                putStringArrayList(ARG_FULLS, ArrayList(options.map { it.fullUrl }))
                putIntArray(ARG_SIZES, options.map { it.size }.toIntArray())
                putStringArrayList(ARG_EDITIONS, ArrayList(options.map { it.edition }))
                putString(ARG_SOURCE, source)
            }
        }
    }

    private var _binding: SheetCoverArtPickerBinding? = null
    private val binding get() = _binding!!

    private var options: List<CoverOption> = emptyList()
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
        val thumbs = args.getStringArrayList(ARG_THUMBS).orEmpty()
        val fulls = args.getStringArrayList(ARG_FULLS).orEmpty()
        val sizes = args.getIntArray(ARG_SIZES) ?: IntArray(0)
        val editions = args.getStringArrayList(ARG_EDITIONS).orEmpty()
        options = thumbs.indices.map { i ->
            CoverOption(thumbs[i], fulls[i], sizes.getOrElse(i) { 0 }, editions.getOrElse(i) { "" })
        }
        selected = savedInstanceState?.getInt(STATE_SELECTED, 0)?.coerceIn(0, (options.size - 1).coerceAtLeast(0)) ?: 0

        binding.optionsCount.text = getString(R.string.cover_picker_options, options.size)
        binding.sourceLabel.text = getString(R.string.cover_picker_from, args.getString(ARG_SOURCE).orEmpty())

        val adapter = OptionsAdapter(options, selected) { selected = it }
        binding.list.layoutManager = GridLayoutManager(requireContext(), 2)
        binding.list.adapter = adapter

        binding.cancelButton.setOnClickListener { dismiss() }
        binding.useButton.setOnClickListener {
            options.getOrNull(selected)?.let {
                parentFragmentManager.setFragmentResult(
                    REQUEST_KEY,
                    Bundle().apply { putString(RESULT_URL, it.fullUrl) }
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

    private class OptionsAdapter(
        private val options: List<CoverOption>,
        private var selected: Int,
        private val onSelect: (Int) -> Unit
    ) : RecyclerView.Adapter<OptionsAdapter.VH>() {

        class VH(val b: ItemCoverArtOptionBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemCoverArtOptionBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = options.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val o = options[position]
            val b = holder.b
            Glide.with(b.image).load(o.thumbUrl).centerCrop().into(b.image)
            b.metaText.text = "${o.size}×${o.size} · ${o.edition}"

            val isSelected = position == selected
            b.selectedBadge.visibility = if (isSelected) View.VISIBLE else View.GONE
            b.card.strokeWidth = if (isSelected) (4 * b.root.resources.displayMetrics.density).toInt() else 0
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
