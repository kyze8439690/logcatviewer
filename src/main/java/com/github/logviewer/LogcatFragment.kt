package com.github.logviewer

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.widget.Toolbar
import androidx.core.content.getSystemService
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.logviewer.databinding.LogcatViewerFragmentLogcatBinding
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import me.zhanghai.android.fastscroll.DefaultAnimationHelper
import me.zhanghai.android.fastscroll.FastScrollerBuilder
import java.io.IOException
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.regex.Pattern

class LogcatFragment :
    Fragment(),
    Toolbar.OnMenuItemClickListener {
    companion object {
        private const val FLUSH_INTERVAL_MS = 50L
        private const val THROTTLE_BUFFER_SIZE = 300
        private const val THROTTLE_SLEEP_MS = 10L
        private const val FLUSH_BATCH_SIZE = 100
        private const val TEXT_FILTER_DEBOUNCE_MS = 300L

        @JvmStatic
        fun newInstance(excludeList: List<Pattern> = emptyList()): LogcatFragment {
            val args = Bundle()
            args.putStringArrayList("exclude_list", ArrayList(excludeList.map { it.pattern() }))
            val fragment = LogcatFragment()
            fragment.arguments = args
            return fragment
        }
    }

    private var _binding: LogcatViewerFragmentLogcatBinding? = null
    private val binding get() = checkNotNull(_binding)
    private val excludeList: MutableList<Pattern> = ArrayList()
    private val adapter = RecentLogcatAdapter()
    private lateinit var history: LogcatHistory
    private val readerLock = Any()
    private val cursor = LogcatCursor()

    @Volatile
    private var readThread: Thread? = null

    private var logProcess: Process? = null
    private val logBuffer = ArrayDeque<LogItem>()
    private val flushHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val flushRunnable = Runnable { flushBuffer() }
    private var emptyViewObserver: RecyclerView.AdapterDataObserver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        history = LogcatHistory(requireContext().cacheDir)
        arguments?.getStringArrayList("exclude_list")?.let {
            for (pattern in it) {
                excludeList.add(Pattern.compile(pattern))
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = LogcatViewerFragmentLogcatBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        // 根布局只处理键盘高度的 padding，不处理 navigation bar
        ViewCompat.setOnApplyWindowInsetsListener(binding.content) { view, insets ->
            val imeHeight = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            view.updatePadding(bottom = imeHeight)
            insets
        }

        // AppBarLayout 设置 status bar 高度的 padding top（背景延伸到 status bar 后面）
        ViewCompat.setOnApplyWindowInsetsListener(binding.appbar) { view, insets ->
            val statusBarHeight = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.updatePadding(top = statusBarHeight)
            insets
        }

        // 输入框负责 navigation bar padding：
        // - 键盘收起时：padding bottom = navigation bar 高度 + 8dp（背景延伸到 navigation bar 后面）
        // - 键盘弹出时：padding bottom = 8dp（去掉 navigation bar 部分，因为键盘已占用空间）
        ViewCompat.setOnApplyWindowInsetsListener(binding.filterInputLayout) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeHeight = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom

            val navBarPadding = if (imeHeight > 0) 0 else systemBars.bottom
            view.updatePadding(
                left = resources.getDimensionPixelSize(R.dimen.logcat_filter_padding_horizontal),
                right = resources.getDimensionPixelSize(R.dimen.logcat_filter_padding_horizontal),
                top = resources.getDimensionPixelSize(R.dimen.logcat_filter_padding_vertical),
                bottom = navBarPadding + resources.getDimensionPixelSize(R.dimen.logcat_filter_padding_vertical),
            )
            insets
        }
        binding.toolbar.setNavigationOnClickListener {
            activity?.onBackPressedDispatcher?.onBackPressed()
        }
        binding.toolbar.setOnMenuItemClickListener(this)
        val spinnerAdapter =
            ArrayAdapter.createFromResource(
                requireContext(),
                R.array.logcat_viewer_logcat_spinner,
                R.layout.logcat_viewer_item_logcat_dropdown,
            )
        spinnerAdapter.setDropDownViewResource(R.layout.logcat_viewer_item_logcat_dropdown)
        binding.spinner.adapter = spinnerAdapter
        binding.spinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    val filter =
                        resources
                            .getStringArray(R.array.logcat_viewer_logcat_spinner)[position]
                    adapter.setLevelFilter(filter.substring(0, 1))
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }

        binding.list.layoutManager = LinearLayoutManager(requireContext())
        binding.list.itemAnimator = null
        binding.list.addItemDecoration(
            DividerItemDecoration(requireContext(), DividerItemDecoration.VERTICAL),
        )
        binding.list.adapter = adapter
        val animHelper = DefaultAnimationHelper(binding.list)
        animHelper.isScrollbarAutoHideEnabled = false
        FastScrollerBuilder(binding.list)
            .useMd2Style()
            .apply { setAnimationHelper(animHelper) }
            .build()
        emptyViewObserver =
            object : RecyclerView.AdapterDataObserver() {
                override fun onChanged() = updateEmptyView()

                override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                    updateEmptyView()
                    val lm = binding.list.layoutManager as LinearLayoutManager
                    val firstVisible = lm.findFirstCompletelyVisibleItemPosition()
                    if (firstVisible == 0 || firstVisible == RecyclerView.NO_POSITION) {
                        lm.scrollToPositionWithOffset(0, 0)
                    }
                }

                override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) =
                    updateEmptyView()
            }
        emptyViewObserver?.let { adapter.registerAdapterDataObserver(it) }
        updateEmptyView()

        // 拦截 BACK 键，在 Container Transition 触发 layout 之前先清空 adapter，避免 RecyclerView 被无限高度 measure
        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    binding.list.adapter = null
                    if (parentFragmentManager.backStackEntryCount > 0) {
                        parentFragmentManager.popBackStack()
                    } else {
                        requireActivity().finishAfterTransition()
                    }
                }
            },
        )

        // 初始化过滤输入框
        setupTextFilter()
    }

    override fun onResume() {
        super.onResume()
        startReadLogcat()
    }

    override fun onPause() {
        super.onPause()
        val process =
            synchronized(logBuffer) {
                readThread = null
                logProcess.also { logProcess = null }
            }
        process?.destroy()
        flushHandler.removeCallbacks(flushRunnable)
    }

    override fun onDestroyView() {
        emptyViewObserver?.let { adapter.unregisterAdapterDataObserver(it) }
        emptyViewObserver = null
        binding.list.adapter = null
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        history.close()
        super.onDestroy()
    }

    private fun startReadLogcat() {
        val worker = Thread({ synchronized(readerLock) { readLogcat() } }, "logcat-activity")
        readThread = worker
        worker.start()
        scheduleFlush()
    }

    @Suppress("PrintStackTrace")
    private fun readLogcat() {
        val worker = Thread.currentThread()
        if (readThread !== worker) return
        val command = mutableListOf("logcat", "-v", "threadtime")
        cursor.resume()?.let { time ->
            val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
            command.add("-T")
            command.add(format.format(time))
        }
        var process: Process? = null
        try {
            process = ProcessBuilder(command).start()
            synchronized(logBuffer) {
                // Pause may have run while the subprocess was still starting.
                if (readThread !== worker) return
                logProcess = process
            }
            process.inputStream.bufferedReader().use { reader ->
                while (readThread === worker) {
                    val line = reader.readLine() ?: break
                    queueLine(line, worker)
                }
            }
        } catch (e: IOException) {
            if (readThread === worker) e.printStackTrace()
        } finally {
            process?.destroy()
            synchronized(logBuffer) {
                if (readThread === worker) {
                    logProcess = null
                    readThread = null
                }
            }
        }
    }

    @Suppress("PrintStackTrace")
    private fun queueLine(line: String, worker: Thread) {
        if (LogItem.IGNORED_LOG.matcher(line).matches() || excludeList.any { it.matcher(line).matches() }) return
        try {
            val item = LogItem(line)
            val generation =
                synchronized(logBuffer) {
                    if (readThread !== worker || !cursor.accept(item)) return
                    history.generation
                }
            history.append(item.origin, generation)
            val throttle =
                synchronized(logBuffer) {
                    if (generation != history.generation) return
                    if (logBuffer.size == RecentLogcatAdapter.MAX_RECENT_ENTRIES) logBuffer.removeFirst()
                    logBuffer.addLast(item)
                    logBuffer.size > THROTTLE_BUFFER_SIZE
                }
            if (throttle) Thread.sleep(THROTTLE_SLEEP_MS)
        } catch (e: ParseException) {
            e.printStackTrace()
        } catch (e: NumberFormatException) {
            e.printStackTrace()
        } catch (e: IllegalStateException) {
            e.printStackTrace()
        }
    }

    private fun scheduleFlush() {
        if (readThread == null && synchronized(logBuffer) { logBuffer.isEmpty() }) return
        flushHandler.postDelayed(flushRunnable, FLUSH_INTERVAL_MS)
    }

    private fun flushBuffer() {
        if (_binding == null || !isResumed) return
        val batch =
            synchronized(logBuffer) {
                if (logBuffer.isEmpty()) {
                    emptyList()
                } else {
                    List(minOf(logBuffer.size, FLUSH_BATCH_SIZE)) { logBuffer.removeFirst() }
                }
            }
        adapter.appendAll(batch)
        scheduleFlush()
    }

    override fun onMenuItemClick(item: MenuItem) =
        when (item.itemId) {
            R.id.clear -> {
                synchronized(logBuffer) {
                    logBuffer.clear()
                    history.clear()
                }
                adapter.clear()
                true
            }

            R.id.export -> {
                val owner = viewLifecycleOwner
                val context = requireContext()
                // Enter export inline to pin the history at the menu action, before dispatching to IO.
                owner.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val exportedFile = ExportLogFileUtils.exportHistory(history) { context.externalCacheDir }
                    owner.withResumed {
                        if (exportedFile == null) {
                            Snackbar
                                .make(
                                    binding.root,
                                    R.string.logcat_viewer_create_log_file_failed,
                                    Snackbar.LENGTH_SHORT,
                                ).show()
                        } else {
                            val uri =
                                LogcatFileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.logcat_fileprovider",
                                    exportedFile,
                                )
                            val shareIntent =
                                Intent(Intent.ACTION_SEND)
                                    .setType("text/plain")
                                    .putExtra(Intent.EXTRA_STREAM, uri)
                            if (context.packageManager.queryIntentActivities(shareIntent, 0).isEmpty()) {
                                Snackbar
                                    .make(
                                        binding.root,
                                        R.string.logcat_viewer_not_support_on_this_device,
                                        Snackbar.LENGTH_SHORT,
                                    ).show()
                            } else {
                                startActivity(shareIntent)
                            }
                        }
                    }
                }
                true
            }

            else -> {
                false
            }
        }

    @OptIn(FlowPreview::class)
    private fun setupTextFilter() {
        val textFilterFlow = MutableStateFlow("")

        // 使用 300ms 防抖处理文字变化
        textFilterFlow
            .debounce(TEXT_FILTER_DEBOUNCE_MS)
            .onEach { filterText ->
                adapter.setTextFilter(filterText.takeIf { it.isNotEmpty() })
            }.launchIn(viewLifecycleOwner.lifecycleScope)

        binding.filterInput.doAfterTextChanged { editable ->
            textFilterFlow.value = editable?.toString() ?: ""
        }

        // 处理键盘搜索按钮
        binding.filterInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard()
                true
            } else {
                false
            }
        }

        // 处理清空按钮点击（收起键盘）
        binding.filterInputLayout.setEndIconOnClickListener {
            binding.filterInput.text?.clear()
            hideKeyboard()
        }
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService<InputMethodManager>()
        imm?.hideSoftInputFromWindow(binding.filterInput.windowToken, 0)
    }

    private fun updateEmptyView() {
        val empty = adapter.itemCount == 0
        binding.emptyView.isVisible = empty
        binding.list.isVisible = !empty
    }
}
