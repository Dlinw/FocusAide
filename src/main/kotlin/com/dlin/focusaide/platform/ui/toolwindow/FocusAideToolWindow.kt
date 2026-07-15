package com.dlin.focusaide.platform.ui.toolwindow

import com.dlin.focusaide.application.ReadingIntent
import com.dlin.focusaide.application.NavigationDirection
import com.dlin.focusaide.application.ReadingOutcome
import com.dlin.focusaide.application.WindowPresentation
import com.dlin.focusaide.domain.Book
import com.dlin.focusaide.domain.ImportResult
import com.dlin.focusaide.domain.ReadingLocator
import com.dlin.focusaide.domain.ReadingSlice
import com.dlin.focusaide.domain.ReadingSurface
import com.dlin.focusaide.domain.TocEntry
import com.dlin.focusaide.publication.PublicationImportException
import com.dlin.focusaide.publication.TxtPublicationImporter
import com.dlin.focusaide.platform.FocusAideBundle
import com.dlin.focusaide.platform.ReadingApplicationService
import com.dlin.focusaide.platform.PageScrollResult
import com.dlin.focusaide.platform.SurfaceCoordinator
import com.dlin.focusaide.platform.SurfaceEpoch
import com.dlin.focusaide.platform.ToolWindowSurface
import com.dlin.focusaide.platform.settings.FocusAideConfigurable
import com.dlin.focusaide.platform.settings.FocusAideSettings
import com.dlin.focusaide.platform.ui.ExternalLinkSupport
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.DataFlavor
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.util.concurrent.CancellationException
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.JTree
import javax.swing.TransferHandler
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class FocusAideToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val view = FocusAideToolWindowView(project)
        val content = toolWindow.contentManager.factory.createContent(view.component, null, false)
        content.setDisposer(view)
        toolWindow.contentManager.addContent(content)
        view.initialize(toolWindow)
    }
}

private class FocusAideToolWindowView(
    private val project: Project,
) : ToolWindowSurface, Disposable {
    private val application: ReadingApplicationService
        get() = service()
    private val coordinator: SurfaceCoordinator
        get() = service()
    private val settings: FocusAideSettings
        get() = service()
    private val richPane = RichReadingPaneFactory.create(
        onExternalLink = { target -> ExternalLinkSupport.confirmAndBrowse(project, target) },
        onInternalLink = { target ->
            coordinator.jumpToAsync(project, target.spineItemId, fragment = target.fragment)
        },
    )
    private val bookModel = DefaultListModel<Book>()
    private val bookList = JBList(bookModel)
    private val search = SearchTextField(false)
    private val tocRoot = DefaultMutableTreeNode(FocusAideBundle.message("toolWindow.toc"))
    private val tocModel = DefaultTreeModel(tocRoot)
    private val tocTree = Tree(tocModel)
    private val progress = JBLabel()
    private var allBooks = emptyList<Book>()
    private var lastPresentation: WindowPresentation? = null
    private var refreshing = false
    @Volatile
    private var disposed = false
    private val flushTimer = Timer(1_000) {
        flushProgressAsync()
    }.apply { isRepeats = false }

    val component: JComponent = buildUi()

    init {
        richPane.setViewportListener(::viewportChanged)
    }

    fun initialize(toolWindow: ToolWindow) {
        coordinator.registerToolWindow(project, this)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            LafManagerListener.TOPIC,
            LafManagerListener { lastPresentation?.let(::render) },
        )
        val visibility = ToolWindowVisibilityTracker(
            onShown = ::onToolWindowShown,
            onHidden = ::onToolWindowHidden,
        )
        project.messageBus.connect(this).subscribe(
            ToolWindowManagerListener.TOPIC,
            object : ToolWindowManagerListener {
                override fun stateChanged(toolWindowManager: com.intellij.openapi.wm.ToolWindowManager) {
                    visibility.update(toolWindow.isVisible)
                }
            },
        )
        visibility.update(toolWindow.isVisible)
        ApplicationManager.getApplication().executeOnPooledThread {
            if (disposed) return@executeOnPooledThread
            runCatching { application.state() }.getOrNull() ?: return@executeOnPooledThread
            com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                if (!disposed && !project.isDisposed) refreshLibrary()
            }
        }
    }

    override fun render(presentation: WindowPresentation) {
        if (disposed) return
        lastPresentation = presentation
        richPane.render(presentation.slice, readingStyle())
        val chapter = presentation.slice.spineTitle.orEmpty()
        val percent = (presentation.slice.wholeBookProgress * 100).toInt().coerceIn(0, 100)
        progress.text = listOf(chapter.takeIf(String::isNotBlank), "$percent%")
            .filterNotNull()
            .joinToString("  ")
        refreshLibrary()
    }

    override fun clear() {
        if (disposed) return
        flushTimer.stop()
        flushProgressAsync()
        lastPresentation = null
        richPane.clear()
        progress.text = ""
    }

    override fun scrollPage(direction: NavigationDirection, onResult: (PageScrollResult) -> Unit) {
        if (disposed) {
            onResult(PageScrollResult.NOT_READY)
            return
        }
        richPane.scrollPage(direction, onResult)
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        flushTimer.stop()
        flushProgressAsync()
        lastPresentation = null
        coordinator.unregisterToolWindow(this)
        richPane.setViewportListener {}
        richPane.dispose()
    }

    private fun buildUi(): JComponent {
        bookList.cellRenderer = BookRenderer { book ->
            application.stateSnapshot()?.bookProgress?.get(book.id) ?: 0.0
        }
        bookList.emptyText.text = FocusAideBundle.message("toolWindow.emptyLibrary")
        bookList.addListSelectionListener { event ->
            if (!event.valueIsAdjusting && !refreshing) selectBook(bookList.selectedValue)
        }
        tocTree.isRootVisible = false
        tocTree.showsRootHandles = true
        tocTree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount != 2) return
                val node = tocTree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
                val value = node.userObject as? TocNode ?: return
                coordinator.jumpToAsync(
                    project,
                    value.entry.spineItemId,
                    normalizedCodePointOffset = value.entry.normalizedCodePointOffset,
                )
            }
        })
        search.textEditor.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = applyBookFilter()
        })

        val libraryPanel = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            border = JBUI.Borders.empty(6)
            add(search, BorderLayout.NORTH)
            add(JBScrollPane(bookList), BorderLayout.CENTER)
        }
        val tocPanel = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            border = JBUI.Borders.empty(6)
            add(JBLabel(FocusAideBundle.message("toolWindow.toc")), BorderLayout.NORTH)
            add(JBScrollPane(tocTree), BorderLayout.CENTER)
        }
        val navigation = JSplitPane(JSplitPane.VERTICAL_SPLIT, libraryPanel, tocPanel).apply {
            resizeWeight = 0.58
            dividerSize = JBUI.scale(4)
            border = JBUI.Borders.empty()
            isOneTouchExpandable = true
            preferredSize = Dimension(JBUI.scale(260), JBUI.scale(500))
        }
        val reader = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            add(richPane.component, BorderLayout.CENTER)
            add(progress.apply { border = JBUI.Borders.empty(4, 8) }, BorderLayout.SOUTH)
        }
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, navigation, reader).apply {
            resizeWeight = 0.25
            dividerSize = JBUI.scale(4)
            border = JBUI.Borders.empty()
            isOneTouchExpandable = true
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) {
                    val desired = if (width < JBUI.scale(720)) {
                        JSplitPane.VERTICAL_SPLIT
                    } else {
                        JSplitPane.HORIZONTAL_SPLIT
                    }
                    if (orientation != desired) {
                        orientation = desired
                        resizeWeight = if (desired == JSplitPane.VERTICAL_SPLIT) 0.38 else 0.25
                    }
                }
            })
        }
        return JBPanel<JBPanel<*>>(BorderLayout()).apply {
            add(toolbar(), BorderLayout.NORTH)
            add(split, BorderLayout.CENTER)
            transferHandler = PublicationTransferHandler(::importPaths)
        }
    }

    private fun toolbar(): JComponent = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(4), JBUI.scale(3))).apply {
        add(JButton(FocusAideBundle.message("toolWindow.import")).apply {
            addActionListener { chooseImports() }
        })
        add(JButton(FocusAideBundle.message("toolWindow.delete")).apply {
            addActionListener { deleteSelectedBook() }
        })
        add(JButton(FocusAideBundle.message("toolWindow.settings")).apply {
            addActionListener {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, FocusAideConfigurable::class.java)
            }
        })
    }

    private fun chooseImports() {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, true)
            .withTitle(FocusAideBundle.message("toolWindow.import"))
            .withFileFilter { file ->
                file.isDirectory || file.extension?.lowercase()?.let(SUPPORTED_EXTENSIONS::contains) == true
            }
        val paths = FileChooser.chooseFiles(descriptor, project, null)
            .filterNot { it.isDirectory }
            .map { VfsUtilCore.virtualToIoFile(it).toPath() }
        importPaths(paths)
    }

    private fun importPaths(paths: List<Path>): Boolean {
        val accepted = paths.filter { it.fileName.toString().substringAfterLast('.', "").lowercase() in SUPPORTED_EXTENSIONS }
        if (accepted.isEmpty()) return false
        val importEpoch = coordinator.captureVisibilityEpoch(project)
        project.service<PublicationImportRunner>().launch(
            title = FocusAideBundle.message("toolWindow.importProgress"),
            operation = { cancellationProbe ->
                val textEncodingOverrides = accepted
                    .filter { it.fileName.toString().endsWith(".txt", ignoreCase = true) }
                    .mapNotNull { source ->
                        cancellationProbe.checkCanceled()
                        val preview = try {
                            TxtPublicationImporter().preview(source, cancellationProbe)
                        } catch (_: PublicationImportException) {
                            return@mapNotNull null
                        }
                        if (!preview.requiresConfirmation) return@mapNotNull null
                        val selected = withContext(Dispatchers.EDT) {
                            val dialog = TextEncodingDialog(project, source.fileName.toString(), preview)
                            if (dialog.showAndGet()) dialog.selectedEncoding else null
                        } ?: throw CancellationException("Text encoding selection was cancelled")
                        source to selected
                    }
                    .toMap()
                application.handle(
                    ReadingIntent.ImportBooks(
                        sources = accepted,
                        cancellationProbe = cancellationProbe,
                        textEncodingOverrides = textEncodingOverrides,
                    ),
                )
            },
            onCompleted = { outcome -> completeImport(outcome, importEpoch) },
        )
        return true
    }

    private fun completeImport(outcome: ReadingOutcome, importEpoch: SurfaceEpoch) {
        if (disposed || project.isDisposed) return
        val completed = outcome as? ReadingOutcome.ImportCompleted ?: return
        val imported = completed.results.filterIsInstance<ImportResult.Imported>()
        refreshLibrary()
        if (coordinator.isVisibilityEpochCurrent(importEpoch)) {
            imported.firstOrNull()?.book?.let { book ->
                coordinator.selectBookAndShowAsync(
                    project,
                    book.id,
                    ReadingSurface.TOOL_WINDOW,
                    expectedEpoch = importEpoch,
                )
            } ?: if (application.stateSnapshot()?.session != null) {
                coordinator.showAsync(
                    project,
                    ReadingSurface.TOOL_WINDOW,
                    expectedEpoch = importEpoch,
                )
            } else {
                Unit
            }
        }
        val failed = completed.results.count { it is ImportResult.Failed }
        progress.text = FocusAideBundle.message("toolWindow.importComplete", imported.size, failed)
        scheduleImportReport {
            if (!disposed && !project.isDisposed) showImportReport(completed.results)
        }
    }

    private fun deleteSelectedBook() {
        val book = bookList.selectedValue ?: return
        val answer = Messages.showYesNoDialog(
            project,
            FocusAideBundle.message("toolWindow.delete.confirm", book.title),
            FocusAideBundle.message("toolWindow.delete"),
            Messages.getQuestionIcon(),
        )
        if (answer != Messages.YES) return
        coordinator.hideAll()
        ApplicationManager.getApplication().executeOnPooledThread {
            application.handle(ReadingIntent.DeleteBook(book.id))
            com.intellij.util.ui.UIUtil.invokeLaterIfNeeded {
                if (!disposed && !project.isDisposed) {
                    refreshLibrary()
                    clear()
                }
            }
        }
    }

    private fun selectBook(book: Book?) {
        if (book == null) return
        coordinator.selectBookAndShowAsync(project, book.id, ReadingSurface.TOOL_WINDOW)
    }

    private fun refreshLibrary() {
        if (disposed) return
        val state = application.stateSnapshot() ?: return
        allBooks = state.books
        applyBookFilter()
        rebuildToc(state.tableOfContents)
        selectCurrentBook()
    }

    private fun applyBookFilter() {
        val query = search.text.trim()
        val filtered = if (query.isEmpty()) {
            allBooks
        } else {
            allBooks.filter { book ->
                book.title.contains(query, ignoreCase = true) ||
                    book.author?.contains(query, ignoreCase = true) == true
            }
        }
        refreshing = true
        try {
            bookModel.removeAllElements()
            filtered.forEach(bookModel::addElement)
        } finally {
            refreshing = false
        }
        selectCurrentBook()
    }

    private fun selectCurrentBook() {
        val id = application.stateSnapshot()?.session?.bookId ?: return
        val index = (0 until bookModel.size).firstOrNull { bookModel.get(it).id == id } ?: return
        refreshing = true
        try {
            bookList.selectedIndex = index
            bookList.ensureIndexIsVisible(index)
        } finally {
            refreshing = false
        }
    }

    private fun rebuildToc(entries: List<TocEntry>) {
        tocRoot.removeAllChildren()
        entries.forEach { tocRoot.add(it.toTreeNode()) }
        tocModel.reload()
        if (entries.isNotEmpty()) tocTree.expandRow(0)
    }

    private fun viewportChanged(fraction: Double) {
        if (disposed || project.isDisposed) return
        val presentation = lastPresentation ?: return
        val locator = presentation.slice.locatorAtViewport(fraction)
        if (locator == application.stateSnapshot()?.session?.locator) return
        coordinator.toolWindowViewportChanged(project, locator) {
            if (!disposed) flushTimer.restart()
        }
    }

    private fun onToolWindowHidden() {
        if (disposed) return
        coordinator.toolWindowHidden(project)
        flushTimer.stop()
        flushProgressAsync()
        lastPresentation = null
        richPane.clear()
        progress.text = ""
    }

    private fun onToolWindowShown() {
        if (disposed || project.isDisposed) return
        coordinator.toolWindowShown(project)
    }

    private fun flushProgressAsync() {
        val existing = ApplicationManager.getApplication()
            .getServiceIfCreated(ReadingApplicationService::class.java)
            ?.takeUnless(ReadingApplicationService::isDisposed)
            ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            existing.handle(ReadingIntent.FlushProgress)
        }
    }

    private fun showImportReport(results: List<ImportResult>) {
        val lines = results.map { result ->
            when (result) {
                is ImportResult.Imported -> {
                    val outcome = if (result.duplicate) {
                        FocusAideBundle.message("toolWindow.importResult.duplicate")
                    } else {
                        FocusAideBundle.message("toolWindow.importResult.imported")
                    }
                    val warnings = result.warnings.takeIf(List<String>::isNotEmpty)
                        ?.joinToString(separator = "; ", prefix = " - ")
                        .orEmpty()
                    "${result.book.sourceFileName}: $outcome$warnings"
                }
                is ImportResult.Failed ->
                    "${result.sourceFileName}: ${result.code} - ${result.message}"
            }
        }
        Messages.showInfoMessage(
            project,
            lines.joinToString("\n"),
            FocusAideBundle.message("toolWindow.importReport"),
        )
    }

    private fun readingStyle(): RichReadingStyle {
        val scheme = EditorColorsManager.getInstance().globalScheme
        return RichReadingStyle(
            fontFamily = scheme.editorFontName,
            fontSize = settings.toolWindowFontSize.takeIf { it > 0 } ?: scheme.editorFontSize,
            lineSpacing = settings.toolWindowLineSpacingPercent / 100.0,
        )
    }

    companion object {
        private val SUPPORTED_EXTENSIONS = setOf("epub", "txt")
    }
}

private class BookRenderer(
    private val progressFor: (Book) -> Double,
) : ColoredListCellRenderer<Book>() {
    override fun customizeCellRenderer(
        list: JList<out Book>,
        value: Book?,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        if (value == null) return
        append(value.title)
        val percent = (progressFor(value) * 100).toInt().coerceIn(0, 100)
        val details = listOfNotNull(value.author, value.format.name, "$percent%").joinToString(" · ")
        if (details.isNotEmpty()) append("  $details", SimpleTextAttributes.GRAYED_ATTRIBUTES)
    }
}

private data class TocNode(val entry: TocEntry) {
    override fun toString(): String = entry.title
}

private fun TocEntry.toTreeNode(): DefaultMutableTreeNode = DefaultMutableTreeNode(TocNode(this)).also { node ->
    children.forEach { node.add(it.toTreeNode()) }
}

internal class ToolWindowVisibilityTracker(
    private val onShown: () -> Unit,
    private val onHidden: () -> Unit,
) {
    private var initialized = false
    private var visible = false

    fun update(isVisible: Boolean) {
        if (!initialized) {
            initialized = true
            visible = isVisible
            if (isVisible) onShown()
            return
        }
        if (visible == isVisible) return
        visible = isVisible
        if (isVisible) onShown() else onHidden()
    }
}

private class PublicationTransferHandler(
    private val importer: (List<Path>) -> Boolean,
) : TransferHandler() {
    override fun canImport(support: TransferSupport): Boolean =
        support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)

    override fun importData(support: TransferSupport): Boolean {
        if (!canImport(support)) return false
        val files = support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*> ?: return false
        return importer(files.filterIsInstance<java.io.File>().map(java.io.File::toPath))
    }

    override fun getSourceActions(component: JComponent): Int = COPY
}
