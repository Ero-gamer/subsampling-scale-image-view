package com.davemorrissey.labs.subscaleview

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.GestureDetector.SimpleOnGestureListener
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import androidx.annotation.AnyThread
import androidx.annotation.AttrRes
import androidx.annotation.CallSuper
import androidx.annotation.CheckResult
import androidx.annotation.ColorInt
import androidx.core.view.ViewConfigurationCompat
import androidx.lifecycle.LifecycleOwner
import com.davemorrissey.labs.subscaleview.decoder.DecoderFactory
import com.davemorrissey.labs.subscaleview.decoder.ImageDecoder
import com.davemorrissey.labs.subscaleview.decoder.ImageRegionDecoder
import com.davemorrissey.labs.subscaleview.decoder.LiJpegTurboRegionDecoder
import com.davemorrissey.labs.subscaleview.decoder.SkiaImageDecoder
import com.davemorrissey.labs.subscaleview.decoder.toUri
import com.davemorrissey.labs.subscaleview.internal.Anim
import com.davemorrissey.labs.subscaleview.internal.BicubicRenderer
import com.davemorrissey.labs.subscaleview.internal.BitmapScaler
import com.davemorrissey.labs.subscaleview.internal.ClearingLifecycleObserver
import com.davemorrissey.labs.subscaleview.internal.CompositeImageEventListener
import com.davemorrissey.labs.subscaleview.internal.GestureListener
import com.davemorrissey.labs.subscaleview.internal.InternalErrorHandler
import com.davemorrissey.labs.subscaleview.internal.ScaleAndTranslate
import com.davemorrissey.labs.subscaleview.internal.SettledScaler
import com.davemorrissey.labs.subscaleview.internal.Tile
import com.davemorrissey.labs.subscaleview.internal.TileDecodeDispatcher
import com.davemorrissey.labs.subscaleview.internal.TileMap
import com.davemorrissey.labs.subscaleview.internal.TileMemory
import com.davemorrissey.labs.subscaleview.internal.TouchEventDelegate
import com.davemorrissey.labs.subscaleview.internal.createBitmapDownscaler
import com.davemorrissey.labs.subscaleview.internal.createBitmapScaler
import com.davemorrissey.labs.subscaleview.internal.getExifOrientation
import com.davemorrissey.labs.subscaleview.internal.isTilingEnabled
import com.davemorrissey.labs.subscaleview.internal.panBy
import com.davemorrissey.labs.subscaleview.internal.sHeight
import com.davemorrissey.labs.subscaleview.internal.sWidth
import com.davemorrissey.labs.subscaleview.internal.scaleBy
import com.davemorrissey.labs.subscaleview.internal.setMatrixArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

@Suppress("MemberVisibilityCanBePrivate")
public open class SubsamplingScaleImageView @JvmOverloads constructor(
	context: Context,
	attrs: AttributeSet? = null,
	@AttrRes defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

	// Bitmap (preview or full image)
	private var bitmap: Bitmap? = null

	// Whether the bitmap is a preview image
	private var bitmapIsPreview: Boolean = false

	// Specifies if a cache handler is also referencing the bitmap. Do not recycle if so.
	private var bitmapIsCached: Boolean = false

	// Uri of full size image
	private var uri: Uri? = null

	// Sample size used to display the whole image when fully zoomed out
	private var fullImageSampleSize: Int = 0

	// Map of zoom level to tile grid
	private var tileMap: TileMap? = null

	// BUG 2 FIX: generation counter. Incremented every time tiles are invalidated.
	// Each loadTile() coroutine captures the generation at launch; if the generation
	// has changed by the time the bitmap is decoded, it's discarded instead of stored.
	// This eliminates the race where low-res tiles (loaded at downSampling=4) overwrite
	// freshly loaded high-res tiles (at downSampling=1) after a resume event.
	private val tileGeneration = AtomicInteger(0)

	private var _downSampling = 1
	public var downSampling: Int = _downSampling
		set(value) {
			require(value > 0 && value.countOneBits() == 1) {
				"Downsampling value must be a positive power of 2"
			}
			if (field != value) {
				field = value
				invalidateTiles()
			}
		}

	// Image orientation setting
	public var orientation: Int = ORIENTATION_0
		set(value) {
			require(value in VALID_ORIENTATIONS)
			if (field == value) return
			field = value
			reset(false)
			invalidate()
			requestLayout()
		}

	// Max scale allowed (prevent infinite zoom)
	public var maxScale: Float = 2F

	// Min scale allowed (prevent infinite zoom)
	private var _minScale: Float = minScale()

	public var minScale: Float
		get() = minScale()
		set(value) {
			_minScale = value
		}

	// Density to reach before loading higher resolution tiles
	private var minimumTileDpi: Int = -1

	// Pan limiting style
	public var panLimit: Int = PAN_LIMIT_INSIDE
		set(value) {
			require(value in VALID_PAN_LIMITS) { "Invalid pan limit: $value" }
			field = value
			if (isReady) {
				fitToBounds(true)
				invalidate()
			}
		}

	@get:ColorInt
	public var tileBackgroundColor: Int
		get() = tileBgPaint?.color ?: Color.TRANSPARENT
		set(@ColorInt value) {
			tileBgPaint = if (Color.alpha(value) == 0) {
				null
			} else {
				Paint().apply {
					style = Paint.Style.FILL
					color = value
				}
			}
			invalidate()
		}

	// Minimum scale type
	public var minimumScaleType: Int = SCALE_TYPE_CENTER_INSIDE
		set(value) {
			require(value in VALID_SCALE_TYPES) { "Invalid scale type: $value" }
			field = value
			if (isReady) {
				fitToBounds(true)
				invalidate()
			}
		}

	// overrides for the dimensions of the generated tiles
	private var maxTileWidth: Int = TILE_SIZE_AUTO
	private var maxTileHeight: Int = TILE_SIZE_AUTO

	public var backgroundDispatcher: CoroutineDispatcher = TileDecodeDispatcher.instance

	/**
	 * Upper bound on the pixel count of one decoded tile. Tiles are split further until they fit, so
	 * a single decode never allocates more than roughly `maxTilePixels * bytesPerPixel`, whatever the
	 * GL texture limit of the device is (on many devices that limit alone would allow a 50+ MB tile).
	 * Set before [setImage]; a value <= 0 disables the cap.
	 */
	public var maxTilePixels: Int = DEFAULT_MAX_TILE_PIXELS

	/**
	 * Upper bound on the pixel count of the always-resident base layer. The base layer's sample size
	 * is raised until it fits; sharper tiles for the visible area are streamed on top of it.
	 * Set before [setImage]; a value <= 0 disables the cap.
	 */
	public var baseLayerMaxPixels: Int = DEFAULT_BASE_LAYER_MAX_PIXELS

	/**
	 * Picks the largest power-of-two sample size that still keeps the decoded tile at least as sharp as
	 * the screen, instead of the more conservative default that oversamples up to 2x per axis (4x the
	 * memory). Recommended on devices with little RAM. Set before [setImage].
	 */
	public var isTightSampling: Boolean = false

	// Whether tiles should be loaded while gestures and animations are still in progress
	public var isEagerLoadingEnabled: Boolean = true

	// Gesture detection settings
	public var isPanEnabled: Boolean = true
		set(value) {
			field = value
			if (!value) {
				vTranslate?.set(
					width / 2f - scale * (sWidth() / 2f),
					height / 2f - scale * (sHeight() / 2f),
				)
				if (isReady) {
					refreshRequiredTiles(load = true)
					invalidate()
				}
			}
		}
	public var isZoomEnabled: Boolean = true
	public var isQuickScaleEnabled: Boolean = true

	// Double tap zoom behaviour
	public var doubleTapZoomScale: Float = 1F

	/**
	 * Ascending zoom levels a double tap steps through (each one above the current scale), then back to
	 * the minimum scale. When set it replaces [doubleTapZoomScale]; unlike re-priming that value after
	 * every tap it cannot be raced by a quick second tap.
	 */
	public var doubleTapZoomStages: FloatArray? = null
	public var doubleTapZoomStyle: Int = ZOOM_FOCUS_FIXED
		set(value) {
			require(value in VALID_ZOOM_STYLES)
			field = value
		}

	/** Double-tap zoom animation duration in milliseconds. */
	public var doubleTapZoomDuration: Int = 500
		set(value) {
			field = value.coerceAtLeast(1)
		}

	/** When false a double tap (and a quick-scale tap) no longer zooms; pinch and pan are unaffected. */
	public var isDoubleTapZoomEnabled: Boolean = true

	// Current scale and scale at start of zoom
	public var scale: Float = 0f
		@JvmSynthetic
		internal set

	@JvmField
	@JvmSynthetic
	internal var scaleStart: Float = 0f

	// Screen coordinate of top-left corner of source image
	@JvmField
	@JvmSynthetic
	internal var vTranslate: PointF? = null

	@JvmField
	@JvmSynthetic
	internal var vTranslateStart: PointF? = null
	private var vTranslateBefore: PointF? = null

	// Source coordinate to center on, used when new position is set externally before view is ready
	private var pendingScale: Float? = null
	private var sPendingCenter: PointF? = null

	@JvmField
	@JvmSynthetic
	internal var sRequestedCenter: PointF? = null

	// Source image dimensions and orientation - dimensions relate to the unrotated image
	public var sWidth: Int = 0
		private set
	public var sHeight: Int = 0
		private set
	private var sOrientation: Int = 0
	private var sRegion: Rect? = null
	private var pRegion: Rect? = null

	// Is two-finger zooming in progress
	@JvmField
	@JvmSynthetic
	internal var isZooming: Boolean = false

	// Is one-finger panning in progress
	@JvmField
	@JvmSynthetic
	internal var isPanning: Boolean = false

	// Is quick-scale gesture in progress
	@JvmField
	@JvmSynthetic
	internal var isQuickScaling: Boolean = false

	// Fling detector
	private var detector: GestureDetector? = null
	private var singleDetector: GestureDetector? = null

	// Tile and image decoding
	private var decoder: ImageRegionDecoder? = null
	private val decoderLock = ReentrantReadWriteLock(true)

	// Decoder factories. Both default to BitmapQuality.STANDARD (ARGB_8888), which is
	// the correct color depth for manga/webtoon — 8 bits per channel, full alpha, no
	// visible banding. Override to BitmapQuality.MEMORY_SAVING (RGB_565) only for
	// severely RAM-limited devices where OOM risk outweighs color quality.
	// RGBA_F16 ("HIGH") has been removed — it doubled memory per tile with no visible
	// benefit on standard sRGB displays.
	public var bitmapDecoderFactory: DecoderFactory<out ImageDecoder> = SkiaImageDecoder.Factory()

	// LiJpegTurboRegionDecoder is the default: it uses libjpeg-turbo (software JPEG
	// decoder via JNI) for large JPEG strip images (height >= 5000px) to bypass the
	// hardware HAL chroma-upsampler bug that produces colored tint bands on some
	// devices. All other images fall back to BitmapRegionDecoder (Skia/hardware).
	public var regionDecoderFactory: DecoderFactory<out ImageRegionDecoder> = LiJpegTurboRegionDecoder.Factory()

	// Debug values
	protected val isDebugDrawingEnabled: Boolean
		get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
			isShowingLayoutBounds
		} else {
			false
		}

	@JvmField
	@JvmSynthetic
	internal var vCenterStart: PointF? = null

	@JvmField
	@JvmSynthetic
	internal var vDistStart: Float = 0f

	@JvmField
	@JvmSynthetic
	internal var quickScaleLastDistance: Float = 0f

	@JvmField
	@JvmSynthetic
	internal var quickScaleMoved: Boolean = false

	@JvmField
	@JvmSynthetic
	internal var quickScaleVLastPoint: PointF? = null

	@JvmField
	@JvmSynthetic
	internal var quickScaleSCenter: PointF? = null

	@JvmField
	@JvmSynthetic
	internal var quickScaleVStart: PointF? = null

	// Scale and center animation tracking
	@JvmField
	@JvmSynthetic
	internal var anim: Anim? = null

	// Whether a ready notification has been sent to subclasses
	@JvmField
	@JvmSynthetic
	internal var isReadySent: Boolean = false

	// Whether a base layer loaded notification has been sent to subclasses
	private var imageLoadedSent: Boolean = false

	// Event listener
	private val onImageEventListeners = CompositeImageEventListener()

	protected val onImageEventListener: OnImageEventListener
		get() = onImageEventListeners

	// Scale and center listener
	public var onStateChangedListener: OnStateChangedListener? = null

	@Suppress("LeakingThis")
	private val touchEventDelegate = TouchEventDelegate(this)

	// Paint objects created once and reused for efficiency
	private var bitmapPaint: Paint? = null
	private var debugTextPaint: Paint? = null
	private var debugLinePaint: Paint? = null
	private var tileBgPaint: Paint? = null

	public var colorFilter: ColorFilter? = null
		set(value) {
			if (field !== value) SsivLog.d(TAG) { "colorFilter ${if (value == null) "off" else "set"}" }
			field = value
			bitmapPaint?.colorFilter = value
		}

	/**
	 * ARGB colour laid over the image after everything else is drawn (tiles, filters, scalers). A colour
	 * mixed into [colorFilter]'s matrix is clamped together with the other adjustments, which hides the tint
	 * wherever they already pushed a channel past white; drawing it on top mixes it with the final pixels.
	 * Covers the image only, not the view's background. `0` (or alpha 0) draws nothing.
	 */
	public var overlayColor: Int = 0
		set(value) {
			if (field == value) return
			SsivLog.d(TAG) { "overlayColor #${Integer.toHexString(value)}" }
			field = value
			invalidate()
		}
	private var overlayPaint: Paint? = null

	/**
	 * Resampling used when a bitmap is drawn magnified (zoomed in past 1:1). On Android 13+ it is
	 * applied live every frame (AGSL, hardware canvas); on older Android it is applied once the
	 * view stops moving (off-screen GLES 3.0). Whenever the bitmap is drawn at or below 1:1, rotated,
	 * or the scaler cannot run, [ImageScaler.DEFAULT] is used. See [ImageScaler].
	 */
	public var scaler: ImageScaler = ImageScaler.DEFAULT
		set(value) {
			if (field != value) {
				field = value
				bitmapScaler = null
				settledScaler?.release()
				settledScaler = null
				// A permanent GL failure disables both regimes, so a retry re-enables both.
				isScalerFailed = false
				isDownscalerFailed = false
				if (value != ImageScaler.DEFAULT && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
					BicubicRenderer.instance.warmUpAsync()
				}
				invalidate()
			}
		}

	/**
	 * Resampling used when a bitmap is drawn minified (zoomed out below 1:1). Independent of
	 * [scaler]; same delivery (AGSL live on Android 13+, settled GLES 3.0 pass before). See
	 * [ImageDownscaler].
	 */
	public var downscaler: ImageDownscaler = ImageDownscaler.DEFAULT
		set(value) {
			if (field != value) {
				field = value
				bitmapDownscaler = null
				settledScaler?.release()
				settledScaler = null
				isScalerFailed = false
				isDownscalerFailed = false
				if (value != ImageDownscaler.DEFAULT && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
					BicubicRenderer.instance.warmUpAsync()
				}
				invalidate()
			}
		}

	private var bitmapScaler: BitmapScaler? = null
	private var bitmapDownscaler: BitmapScaler? = null

	// Pre-Android-13 scaler: see [SettledScaler]. Created lazily on the first eligible draw.
	private var settledScaler: SettledScaler? = null
	private val settleVisibleRect = Rect()
	private val settleHost = object : SettledScaler.Host {
		override fun isBusy(): Boolean = anim != null || isZooming || isPanning || isQuickScaling

		override fun fillSignature(out: SettledScaler.Signature): Boolean = fillSettleSignature(out)

		override fun collectItems(out: MutableList<BicubicRenderer.Item>): Boolean = collectSettleItems(out)

		override fun onPermanentFailure() {
			// The settled path shares one GL program for both regimes: a failure is global.
			isScalerFailed = true
			isDownscalerFailed = true
			settledScaler?.release()
			settledScaler = null
		}
	}

	// Set when a scaler could not be created or threw while drawing; disables it until [scaler] changes.
	private var isScalerFailed = false
	private var isDownscalerFailed = false

	private var pendingState: ImageViewState? = null

	private var stateRestoreStrategy: Int = RESTORE_STRATEGY_NONE

	// Volatile fields used to reduce object creation
	private var satTemp: ScaleAndTranslate? = null
	private var matrix2: Matrix? = null
	private var sRect: RectF? = null
	private val srcArray = FloatArray(8)
	private val dstArray = FloatArray(8)

	public val isReady: Boolean
		get() = isReadySent

	// The logical density of the display
	private val density = context.resources.displayMetrics.density
	private val viewConfig = ViewConfiguration.get(context)
	protected val coroutineScope: CoroutineScope = CoroutineScope(
		Dispatchers.Main.immediate + InternalErrorHandler() + SupervisorJob(),
	)

	init {
		// ZOOM LEVEL FIX: lowering dpi values doubles the effective max/double-tap zoom.
		// setMinimumDpi(N) computes maxScale = screenDPI/N. At 160dpi target on a 320dpi
		// screen you get maxScale=2. At 80dpi you get maxScale=4, giving full 1:1 reading
		// zoom on typical phone screens. On lower-DPI devices like Android TV (96dpi) the
		// old value of 160 meant maxScale<1 — impossible to zoom IN at all.
		TileMemory.register(this)
		setMinimumDpi(80)
		setDoubleTapZoomDpi(80)
		setMinimumTileDpi(320)
		setGestureDetector(context)
		val ta = context.obtainStyledAttributes(attrs, R.styleable.SubsamplingScaleImageView, defStyleAttr, 0)
		downSampling = ta.getInt(R.styleable.SubsamplingScaleImageView_downSampling, downSampling)
		isPanEnabled = ta.getBoolean(R.styleable.SubsamplingScaleImageView_panEnabled, isPanEnabled)
		isZoomEnabled = ta.getBoolean(R.styleable.SubsamplingScaleImageView_zoomEnabled, isZoomEnabled)
		doubleTapZoomStyle = ta.getInt(R.styleable.SubsamplingScaleImageView_doubleTapZoomStyle, doubleTapZoomStyle)
		isQuickScaleEnabled =
			ta.getBoolean(R.styleable.SubsamplingScaleImageView_quickScaleEnabled, isQuickScaleEnabled)
		panLimit = ta.getInt(R.styleable.SubsamplingScaleImageView_panLimit, panLimit)
		stateRestoreStrategy = ta.getInt(R.styleable.SubsamplingScaleImageView_restoreStrategy, stateRestoreStrategy)
		tileBackgroundColor = ta.getColor(
			R.styleable.SubsamplingScaleImageView_tileBackgroundColor,
			Color.TRANSPARENT,
		)
		val assetName = ta.getString(R.styleable.SubsamplingScaleImageView_assetName)
		if (!assetName.isNullOrBlank()) {
			setImage(ImageSource.asset(assetName))
		} else {
			val resId = ta.getResourceId(R.styleable.SubsamplingScaleImageView_src, 0)
			if (resId != 0) {
				setImage(ImageSource.resource(resId))
			}
		}
		ta.recycle()
	}

	@JvmOverloads
	public fun setImage(imageSource: ImageSource, previewSource: ImageSource? = null, state: ImageViewState? = null) {
		reset(true)
		state?.let { restoreState(it) }
		pendingState?.let { restoreState(it) }

		if (previewSource != null) {
			require(imageSource !is ImageSource.Bitmap) {
				"Preview image cannot be used when a bitmap is provided for the main image"
			}
			require(imageSource.sWidth > 0 && imageSource.sHeight > 0) {
				"Preview image cannot be used unless dimensions are provided for the main image"
			}
			this.sWidth = imageSource.sWidth
			this.sHeight = imageSource.sHeight
			this.pRegion = previewSource.region
			when (previewSource) {
				is ImageSource.Bitmap -> {
					this.bitmapIsCached = previewSource.isCached
					onPreviewLoaded(previewSource.bitmap)
				}

				else -> {
					val uri = (previewSource as? ImageSource.Uri)?.uri ?: Uri.parse(
						ContentResolver.SCHEME_ANDROID_RESOURCE + "://" + context.packageName + "/" +
							(previewSource as ImageSource.Resource).resourceId,
					)
					loadBitmap(uri, true)
				}
			}
		}

		when (imageSource) {
			is ImageSource.Bitmap -> {
				val region = imageSource.region
				if (region != null) {
					onImageLoaded(
						Bitmap.createBitmap(
							imageSource.bitmap,
							region.left,
							region.top,
							region.width(),
							region.height(),
						),
						ORIENTATION_0,
						false,
					)
				} else {
					onImageLoaded(imageSource.bitmap, ORIENTATION_0, imageSource.isCached)
				}
			}

			else -> {
				sRegion = imageSource.region
				uri = imageSource.toUri(context).also { uri ->
					if (imageSource.isTilingEnabled || sRegion != null) {
						// Load the bitmap using tile decoding.
						initTiles(regionDecoderFactory, uri)
					} else {
						// Load the bitmap as a single image.
						loadBitmap(uri, false)
					}
				}
			}
		}
	}

	@CallSuper
	public open fun recycle() {
		reset(true)
		bitmapPaint = null
		bitmapScaler = null
		bitmapDownscaler = null
		settledScaler?.release()
		settledScaler = null
		debugTextPaint = null
		debugLinePaint = null
		tileBgPaint = null
	}

	/**
	 * Re-evaluates which tiles are needed. Call when something outside this view changed what part of
	 * it is on screen (see [computeTileWindow]) without this view being redrawn, e.g. its parent list
	 * scrolled.
	 */
	public fun requestTileRefresh() {
		if (isReadySent) {
			refreshRequiredTiles(load = true)
		}
	}

	/**
	 * Releases decoded tiles in response to [android.content.ComponentCallbacks2.onTrimMemory].
	 * Everything dropped is re-decoded on demand; the base layer is only dropped once the app is in
	 * the background, where the next draw rebuilds it.
	 */
	public fun trimMemory(level: Int) {
		val tiles = tileMap ?: return
		when {
			level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
				tiles.recycleAll()
				tileMap = null
				invalidate()
			}

			level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
				for (layer in tiles.values) {
					for (tile in layer) {
						if (tile.sampleSize != fullImageSampleSize) tile.recycle()
					}
				}
			}

			level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
				viewRectToSource(0f, 0f, width.toFloat(), height.toFloat(), strictSRect)
				for (layer in tiles.values) {
					for (tile in layer) {
						if (tile.sampleSize != fullImageSampleSize && !tile.intersects(strictSRect)) tile.recycle()
					}
				}
			}
		}
	}

	override fun onWindowVisibilityChanged(visibility: Int) {
		super.onWindowVisibilityChanged(visibility)
		if (visibility == VISIBLE && isReadySent) {
			refreshRequiredTiles(load = true)
			invalidate()
		}
	}

	@CheckResult
	public fun snapshot(config: Bitmap.Config? = null): Bitmap? = bitmap?.let {
		if (!it.isRecycled) {
			// Triple-Elvis: the parameter config (nullable), then the bitmap's own config
			// (also nullable on some devices), then a guaranteed non-null ARGB_8888 fallback.
			// This avoids the Kotlin compilation error "Bitmap.Config? vs Bitmap.Config"
			// when passing directly to Bitmap.copy() which requires a non-null Config.
			val resolvedConfig: Bitmap.Config = config ?: it.config ?: Bitmap.Config.ARGB_8888
			it.copy(resolvedConfig, false)
		} else {
			null
		}
	}

	public fun setMinimumDpi(dpi: Int) {
		val metrics = resources.displayMetrics
		val averageDpi = (metrics.xdpi + metrics.ydpi) / 2
		maxScale = averageDpi / dpi
	}

	public fun setMaximumDpi(dpi: Int) {
		val metrics = resources.displayMetrics
		val averageDpi = (metrics.xdpi + metrics.ydpi) / 2
		_minScale = averageDpi / dpi
	}

	public fun setMinimumTileDpi(minimumTileDpi: Int) {
		val metrics = resources.displayMetrics
		val averageDpi = (metrics.xdpi + metrics.ydpi) / 2
		val newDpi = minOf(averageDpi, minimumTileDpi.toFloat()).toInt()
		if (newDpi == this.minimumTileDpi) return
		this.minimumTileDpi = newDpi
		if (isReady) {
			reset(false)
			invalidate()
		}
	}

	/**
	 * Sets the maximum tile size in pixels. Smaller tiles reduce peak memory at the cost of
	 * more decode calls while panning. Use [TILE_SIZE_AUTO] to let SSIV use the canvas maximum.
	 * Safe to call before or after image load — triggers a reset+redraw if already ready.
	 */
	public fun setMaxTileSize(maxWidth: Int, maxHeight: Int) {
		if (maxWidth == maxTileWidth && maxHeight == maxTileHeight) return
		this.maxTileWidth = maxWidth
		this.maxTileHeight = maxHeight
		if (isReady) {
			reset(false)
			invalidate()
		}
	}

	public fun setDoubleTapZoomDpi(dpi: Int) {
		val metrics = resources.displayMetrics
		val averageDpi = (metrics.xdpi + metrics.ydpi) / 2
		doubleTapZoomScale = averageDpi / dpi
	}

	@JvmSynthetic
	internal fun setGestureDetector(context: Context) {
		detector = GestureDetector(context, GestureListener(this))
		singleDetector = GestureDetector(
			context,
			object : SimpleOnGestureListener() {
				override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
					performClick()
					return true
				}
			},
		)
	}

	override fun setOnLongClickListener(listener: OnLongClickListener?) {
		if (!isLongClickable) {
			isLongClickable = true
		}
		touchEventDelegate.onLongClickListener = listener
	}

	@Deprecated("Use addOnImageEventListener() instead")
	public fun setOnImageEventListener(listener: OnImageEventListener?) {
		onImageEventListeners.clearListeners()
		if (listener != null) {
			onImageEventListeners.addListener(listener)
		}
	}

	public fun addOnImageEventListener(listener: OnImageEventListener) {
		onImageEventListeners.addListener(listener)
	}

	public fun removeOnImageEventListener(listener: OnImageEventListener) {
		onImageEventListeners.removeListener(listener)
	}

	override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
		val sCenter = getCenter()
		if (isReadySent && sCenter != null) {
			anim = null
			pendingScale = scale
			sPendingCenter = sCenter
		}
	}

	override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
		val widthSpecMode = MeasureSpec.getMode(widthMeasureSpec)
		val heightSpecMode = MeasureSpec.getMode(heightMeasureSpec)
		val parentWidth = MeasureSpec.getSize(widthMeasureSpec)
		val parentHeight = MeasureSpec.getSize(heightMeasureSpec)
		val resizeWidth = widthSpecMode != MeasureSpec.EXACTLY
		val resizeHeight = heightSpecMode != MeasureSpec.EXACTLY
		var width = parentWidth
		var height = parentHeight
		if (sWidth > 0 && sHeight > 0) {
			if (resizeWidth && resizeHeight) {
				width = sWidth()
				height = sHeight()
			} else if (resizeHeight) {
				height = (sHeight().toDouble() / sWidth().toDouble() * width).toInt()
			} else if (resizeWidth) {
				width = (sWidth().toDouble() / sHeight().toDouble() * height).toInt()
			}
		}
		width = width.coerceAtLeast(suggestedMinimumWidth)
		height = height.coerceAtLeast(suggestedMinimumHeight)
		setMeasuredDimension(width, height)
	}

	override fun onDraw(canvas: Canvas) {
		super.onDraw(canvas)
		createPaints()

		if ((sWidth == 0) || (sHeight == 0) || (width == 0) || (height == 0)) {
			return
		}

		// BUG 1 FIX: initialiseBaseLayer is now also triggered from onTilesInited,
		// so this check becomes a no-op for the first draw in most cases.
		if (tileMap == null && decoder != null) {
			initialiseBaseLayer(getMaxBitmapDimensions(canvas))
		}

		if (!checkReady()) {
			return
		}

		preDraw()
		processAnimation()

		val tiles = tileMap
		if (tiles != null && isBaseLayerReady()) {
			val sampleSize = calculateInSampleSize(scale).coerceAtMost(fullImageSampleSize)
			val hasMissingTiles = tiles.hasMissingTiles(sampleSize)

			for ((key, value) in tiles) {
				if (key == sampleSize || hasMissingTiles) {
					for (tile in value) {
						sourceToViewRect(tile.sRect, tile.vRect)
						// Snapshot tile.bitmap to a local val. Tile.bitmap is @Volatile and
						// written by background coroutines; snapshotting once prevents a race
						// between the null-check here and the subsequent !! dereference below.
						val tileBitmap = tile.bitmap
						if (tileBitmap != null && !tileBitmap.isRecycled) {
							tileBgPaint?.let {
								canvas.drawRect(tile.vRect, it)
							}
							// ORIENTATION_0 (always, in the reader): the matrix would be plain scale + translate onto
							// vRect, which drawBitmap(src, null, dst) does without the per-tile setPolyToPoly JNI call.
							val rotation = getRequiredRotation()
							if (rotation != ORIENTATION_0) {
								if (matrix2 == null) {
									matrix2 = Matrix()
								}
								matrix2!!.reset()
								setMatrixArray(
									srcArray,
									0f,
									0f,
									tileBitmap.width.toFloat(),
									0f,
									tileBitmap.width.toFloat(),
									tileBitmap.height.toFloat(),
									0f,
									tileBitmap.height.toFloat(),
								)
								if (rotation == ORIENTATION_90) {
									setMatrixArray(
										dstArray,
										tile.vRect.right.toFloat(),
										tile.vRect.top.toFloat(),
										tile.vRect.right.toFloat(),
										tile.vRect.bottom.toFloat(),
										tile.vRect.left.toFloat(),
										tile.vRect.bottom.toFloat(),
										tile.vRect.left.toFloat(),
										tile.vRect.top.toFloat(),
									)
								} else if (rotation == ORIENTATION_180) {
									setMatrixArray(
										dstArray,
										tile.vRect.right.toFloat(),
										tile.vRect.bottom.toFloat(),
										tile.vRect.left.toFloat(),
										tile.vRect.bottom.toFloat(),
										tile.vRect.left.toFloat(),
										tile.vRect.top.toFloat(),
										tile.vRect.right.toFloat(),
										tile.vRect.top.toFloat(),
									)
								} else if (rotation == ORIENTATION_270) {
									setMatrixArray(
										dstArray,
										tile.vRect.left.toFloat(),
										tile.vRect.bottom.toFloat(),
										tile.vRect.left.toFloat(),
										tile.vRect.top.toFloat(),
										tile.vRect.right.toFloat(),
										tile.vRect.top.toFloat(),
										tile.vRect.right.toFloat(),
										tile.vRect.bottom.toFloat(),
									)
								}
								matrix2!!.setPolyToPoly(srcArray, 0, dstArray, 0, 4)
							}
							if (!drawWithScaler(
									canvas,
									tileBitmap,
									tile.vRect.left.toFloat(),
									tile.vRect.top.toFloat(),
									tile.vRect.width().toFloat() / tileBitmap.width,
									tile.vRect.height().toFloat() / tileBitmap.height,
								)
							) {
								if (rotation == ORIENTATION_0) {
									canvas.drawBitmap(tileBitmap, null, tile.vRect, bitmapPaint)
								} else {
									canvas.drawBitmap(tileBitmap, matrix2!!, bitmapPaint)
								}
							}
							if (isDebugDrawingEnabled) {
								canvas.drawRect(tile.vRect, debugLinePaint!!)
							}
						} else if (tile.isLoading && isDebugDrawingEnabled) {
							canvas.drawText(
								"LOADING",
								(tile.vRect.left + px(5)).toFloat(),
								(tile.vRect.top + px(35)).toFloat(),
								debugTextPaint!!,
							)
						}
						if (tile.isVisible && isDebugDrawingEnabled) {
							canvas.drawText(
								"ISS ${tile.sampleSize} RECT ${tile.sRect.top},${tile.sRect.left}," +
									"${tile.sRect.bottom},${tile.sRect.right}",
								(tile.vRect.left + px(5)).toFloat(),
								(tile.vRect.top + px(15)).toFloat(),
								debugTextPaint!!,
							)
						}
					}
				}
			}
		} else if (bitmap != null && !bitmap!!.isRecycled) {
			var xScale = scale
			var yScale = scale
			if (bitmapIsPreview) {
				xScale = scale * (sWidth.toFloat() / bitmap!!.width)
				yScale = scale * (sHeight.toFloat() / bitmap!!.height)
			} else if (_downSampling != 1) {
				xScale *= _downSampling
				yScale *= _downSampling
			}
			if (matrix2 == null) {
				matrix2 = Matrix()
			}
			matrix2!!.reset()
			matrix2!!.postScale(xScale, yScale)
			matrix2!!.postRotate(getRequiredRotation().toFloat())
			matrix2!!.postTranslate(vTranslate!!.x, vTranslate!!.y)
			if (getRequiredRotation() == ORIENTATION_180) {
				matrix2!!.postTranslate(scale * sWidth, scale * sHeight)
			} else if (getRequiredRotation() == ORIENTATION_90) {
				matrix2!!.postTranslate(scale * sHeight, 0f)
			} else if (getRequiredRotation() == ORIENTATION_270) {
				matrix2!!.postTranslate(0f, scale * sWidth)
			}
			if (tileBgPaint != null) {
				if (sRect == null) {
					sRect = RectF()
				}
				sRect!!.set(
					0f,
					0f,
					(if (bitmapIsPreview) bitmap!!.width else sWidth).toFloat(),
					(if (bitmapIsPreview) bitmap!!.height else sHeight).toFloat(),
				)
				matrix2!!.mapRect(sRect)
				canvas.drawRect(sRect!!, tileBgPaint!!)
			}
			if (!drawWithScaler(canvas, bitmap!!, vTranslate!!.x, vTranslate!!.y, xScale, yScale)) {
				canvas.drawBitmap(bitmap!!, matrix2!!, bitmapPaint)
			}
		}
		drawSettledOverlay(canvas)
		drawOverlayColor(canvas)
		if (isDebugDrawingEnabled) {
			canvas.drawText(
				"Scale: " + String.format(Locale.ENGLISH, "%.2f", scale) + " (" + String.format(
					Locale.ENGLISH,
					"%.2f",
					minScale(),
				) + " - " + String.format(
					Locale.ENGLISH,
					"%.2f",
					maxScale,
				) + ")",
				px(5).toFloat(),
				px(15).toFloat(),
				debugTextPaint!!,
			)
			canvas.drawText(
				"Translate: " + String.format(Locale.ENGLISH, "%.2f", vTranslate!!.x) + ":" + String.format(
					Locale.ENGLISH,
					"%.2f",
					vTranslate!!.y,
				),
				px(5).toFloat(),
				px(30).toFloat(),
				debugTextPaint!!,
			)
			val center = getCenter()
			canvas.drawText(
				"Source center: " + String.format(Locale.ENGLISH, "%.2f", center!!.x) + ":" + String.format(
					Locale.ENGLISH,
					"%.2f",
					center.y,
				),
				px(5).toFloat(),
				px(45).toFloat(),
				debugTextPaint!!,
			)
		}
	}

	/**
	 * Draws [source] through the selected [scaler] (magnified) or [downscaler] (minified) and
	 * returns `true`, or returns `false` (having drawn nothing) when the caller must draw with the
	 * default bilinear path. Only unrotated hardware-canvas draws whose scale is clearly above or
	 * clearly below 1 on both axes qualify.
	 */
	private fun drawWithScaler(
		canvas: Canvas,
		source: Bitmap,
		originX: Float,
		originY: Float,
		scaleX: Float,
		scaleY: Float,
	): Boolean {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
		val magnified = scaleX > MIN_SCALER_MAGNIFICATION && scaleY > MIN_SCALER_MAGNIFICATION
		val minified = scaleX < MAX_DOWNSCALER_SCALE && scaleY < MAX_DOWNSCALER_SCALE
		if (magnified) {
			if (scaler == ImageScaler.DEFAULT || isScalerFailed) return false
		} else if (minified) {
			if (downscaler == ImageDownscaler.DEFAULT || isDownscalerFailed) return false
		} else {
			return false
		}
		if (!canvas.isHardwareAccelerated || getRequiredRotation() != ORIENTATION_0) return false
		return try {
			val impl = if (magnified) {
				bitmapScaler ?: createBitmapScaler(scaler)?.also { bitmapScaler = it }
			} else {
				bitmapDownscaler ?: createBitmapDownscaler(downscaler)?.also { bitmapDownscaler = it }
			}
			if (impl == null) {
				if (magnified) isScalerFailed = true else isDownscalerFailed = true
				false
			} else {
				impl.draw(canvas, source, originX, originY, scaleX, scaleY, colorFilter)
				true
			}
		} catch (e: Throwable) {
			SsivLog.w(TAG, "Scaler failed, falling back to the default (magnified=$magnified): $e")
			if (magnified) {
				isScalerFailed = true
				bitmapScaler = null
			} else {
				isDownscalerFailed = true
				bitmapDownscaler = null
			}
			false
		}
	}

	override fun onDetachedFromWindow() {
		// Free the viewport-sized overlay (and cancel its pending bake) while off-screen, and drop
		// the AGSL scaler, which keeps a reference to the last bitmap it drew.
		settledScaler?.release()
		settledScaler = null
		bitmapScaler = null
		bitmapDownscaler = null
		touchEventDelegate.reset() // drops a pending long-click so it cannot fire on the next image
		super.onDetachedFromWindow()
	}

	/** Draws [overlayColor] over the displayed image rectangle (axis aligned for every supported rotation). */
	private fun drawOverlayColor(canvas: Canvas) {
		val color = overlayColor
		if (Color.alpha(color) == 0 || vTranslate == null) return
		val x0 = sourceToViewX(0f)
		val y0 = sourceToViewY(0f)
		val x1 = sourceToViewX(sWidth().toFloat())
		val y1 = sourceToViewY(sHeight().toFloat())
		val paint = overlayPaint ?: Paint().also { overlayPaint = it }
		paint.color = color
		canvas.drawRect(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1), paint)
	}

	/** Draws (or schedules) the settled bicubic overlay used below Android 13. */
	private fun drawSettledOverlay(canvas: Canvas) {
		val magnifyOff = scaler == ImageScaler.DEFAULT || isScalerFailed
		val minifyOff = downscaler == ImageDownscaler.DEFAULT || isDownscalerFailed
		if ((magnifyOff && minifyOff) || Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			settledScaler?.let {
				it.release()
				settledScaler = null
			}
			return
		}
		val settled = settledScaler ?: SettledScaler(this, settleHost).also { settledScaler = it }
		settled.onDraw(canvas, colorFilter)
	}

	/**
	 * Describes what [onDraw] currently draws. Returns `false` when a settled overlay must not be
	 * used: not ready, rotated, a tile background is set, tiles are still missing, or the content is
	 * not magnified.
	 */
	private fun fillSettleSignature(out: SettledScaler.Signature): Boolean {
		val translate = vTranslate ?: return settleSkip("no transform yet")
		if (!isReady || tileBgPaint != null || getRequiredRotation() != ORIENTATION_0) {
			return settleSkip("not ready, tile background set or rotated")
		}
		if (width <= 0 || height <= 0) return settleSkip("view has no size")
		val visible = settleVisibleRect
		if (!getLocalVisibleRect(visible) || visible.isEmpty) return settleSkip("view not visible")
		var hash = 1
		var minMagnification = Float.MAX_VALUE
		var maxMagnification = 0f
		val drawn = forEachDrawnBitmap { drawnBitmap, _, _, sx, sy ->
			hash = 31 * hash + System.identityHashCode(drawnBitmap)
			minMagnification = minOf(minMagnification, sx, sy)
			maxMagnification = maxOf(maxMagnification, sx, sy)
		}
		if (!drawn) return settleSkip("tiles missing")
		// All drawn bitmaps must be in the same regime: magnified (bicubic) or minified (DPID).
		val magnified = minMagnification > MIN_SCALER_MAGNIFICATION && !(scaler == ImageScaler.DEFAULT || isScalerFailed)
		val minified = maxMagnification < MAX_DOWNSCALER_SCALE && !(downscaler == ImageDownscaler.DEFAULT || isDownscalerFailed)
		if (!magnified && !minified) {
			return settleSkip("neither magnified nor minified enough for the scaler, or the scaler failed")
		}
		out.minify = !magnified
		out.scaler = if (magnified) scaler else ImageScaler.DEFAULT
		out.scale = scale
		out.translateX = translate.x
		out.translateY = translate.y
		out.viewWidth = width
		out.viewHeight = height
		out.visible.set(visible)
		out.contentHash = hash
		lastSettleSkip = null
		return true
	}

	private var lastSettleSkip: String? = null

	/** Logs why no settled overlay is used, once per change of reason, and answers `false`. */
	private fun settleSkip(reason: String): Boolean {
		if (reason != lastSettleSkip) {
			lastSettleSkip = reason
			SsivLog.v(TAG) { "settled overlay not used: $reason" }
		}
		return false
	}

	/** Lists the currently drawn bitmaps that intersect the visible area. */
	private fun collectSettleItems(out: MutableList<BicubicRenderer.Item>): Boolean {
		val visible = settleVisibleRect
		if (!getLocalVisibleRect(visible)) return false
		return forEachDrawnBitmap { drawnBitmap, x, y, sx, sy ->
			if (x < visible.right && y < visible.bottom &&
				x + drawnBitmap.width * sx > visible.left && y + drawnBitmap.height * sy > visible.top
			) {
				out.add(BicubicRenderer.Item(drawnBitmap, x, y, sx, sy))
			}
		}
	}

	/**
	 * Mirrors exactly which bitmaps [onDraw] draws (same layer choice, same placement) and calls
	 * [action] with (bitmap, left, top, destination pixels per source pixel x/y) for each. Returns
	 * `false` if nothing complete can be drawn (missing tiles, no bitmap).
	 */
	private inline fun forEachDrawnBitmap(action: (Bitmap, Float, Float, Float, Float) -> Unit): Boolean {
		val tiles = tileMap
		if (tiles != null && isBaseLayerReady()) {
			val sampleSize = calculateInSampleSize(scale).coerceAtMost(fullImageSampleSize)
			if (tiles.hasMissingTiles(sampleSize)) return false
			val layer = tiles[sampleSize] ?: return false
			var any = false
			for (tile in layer) {
				val tileBitmap = tile.bitmap
				if (tileBitmap == null || tileBitmap.isRecycled) continue
				sourceToViewRect(tile.sRect, tile.vRect)
				action(
					tileBitmap,
					tile.vRect.left.toFloat(),
					tile.vRect.top.toFloat(),
					tile.vRect.width().toFloat() / tileBitmap.width,
					tile.vRect.height().toFloat() / tileBitmap.height,
				)
				any = true
			}
			return any
		}
		val wholeBitmap = bitmap
		val translate = vTranslate
		if (wholeBitmap != null && !wholeBitmap.isRecycled && translate != null) {
			var xScale = scale
			var yScale = scale
			if (bitmapIsPreview) {
				xScale = scale * (sWidth.toFloat() / wholeBitmap.width)
				yScale = scale * (sHeight.toFloat() / wholeBitmap.height)
			} else if (_downSampling != 1) {
				xScale *= _downSampling
				yScale *= _downSampling
			}
			action(wholeBitmap, translate.x, translate.y, xScale, yScale)
			return true
		}
		return false
	}

	private fun getMaxBitmapDimensions(canvas: Canvas) = Point(
		minOf(canvas.maximumBitmapWidth, maxTileWidth),
		minOf(canvas.maximumBitmapHeight, maxTileHeight),
	)

	@Synchronized
	private fun initialiseBaseLayer(maxTileDimensions: Point) {
		satTemp = ScaleAndTranslate(0f, PointF(0f, 0f))
		fitToBounds(true, satTemp!!)

		fullImageSampleSize = calculateInSampleSize(satTemp!!.scale)
		if (fullImageSampleSize > 1 && !isTightSampling) {
			fullImageSampleSize /= 2
		}
		val basePixelCap = baseLayerMaxPixels
		if (basePixelCap > 0) {
			val totalPixels = sWidth().toLong() * sHeight()
			while (fullImageSampleSize < MAX_SAMPLE_SIZE &&
				totalPixels / (fullImageSampleSize.toLong() * fullImageSampleSize) > basePixelCap
			) {
				fullImageSampleSize *= 2
			}
		}
		if (fullImageSampleSize == 1 && sRegion == null && sWidth() < maxTileDimensions.x && sHeight() < maxTileDimensions.y &&
			(maxTilePixels <= 0 || sWidth().toLong() * sHeight() <= maxTilePixels)
		) {
			decoder?.recycle()
			decoder = null
			loadBitmap(uri!!, false)
		} else {
			initialiseTileMap(maxTileDimensions)
			val baseGrid: List<Tile>? = tileMap!![fullImageSampleSize]
			if (baseGrid != null) {
				for (baseTile in baseGrid) {
					loadTile(decoder!!, baseTile)
				}
			}
			refreshRequiredTiles(load = true)
		}
	}

	@SuppressLint("ClickableViewAccessibility")
	override fun onTouchEvent(event: MotionEvent): Boolean {
		anim = if (anim != null && !anim!!.interruptible) {
			requestDisallowInterceptTouchEvent(true)
			return true
		} else {
			try {
				anim?.listener?.onInterruptedByUser()
			} catch (e: Exception) {
				SsivLog.w(TAG, "Error thrown by animation listener", e)
			}
			null
		}

		if (vTranslate == null) {
			singleDetector?.onTouchEvent(event)
			return true
		}
		if (!isQuickScaling && detector?.onTouchEvent(event) != false) {
			isZooming = false
			isPanning = false
			touchEventDelegate.reset()
			return true
		}
		if (vTranslateStart == null) {
			vTranslateStart = PointF(0f, 0f)
		}
		if (vTranslateBefore == null) {
			vTranslateBefore = PointF(0f, 0f)
		}
		if (vCenterStart == null) {
			vCenterStart = PointF(0f, 0f)
		}

		val scaleBefore = scale
		vTranslateBefore!!.set(vTranslate!!)
		val handled = touchEventDelegate.dispatchTouchEvent(event)
		sendStateChanged(scaleBefore, checkNotNull(vTranslateBefore), ORIGIN_TOUCH)
		return handled || super.onTouchEvent(event)
	}

	@JvmSynthetic
	internal fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
		parent?.requestDisallowInterceptTouchEvent(disallowIntercept)
	}

	@JvmOverloads
	@CheckResult
	public fun getCenter(outPoint: PointF = PointF()): PointF? {
		val mX = width / 2
		val mY = height / 2
		return viewToSourceCoord(mX.toFloat(), mY.toFloat(), outPoint)
	}

	public fun viewToSourceCoord(vxy: PointF): PointF? = viewToSourceCoord(vxy.x, vxy.y, PointF())

	public fun viewToSourceCoord(vx: Float, vy: Float): PointF? = viewToSourceCoord(vx, vy, PointF())

	private fun initialiseTileMap(maxTileDimensions: Point) {
		tileMap?.recycleAll()
		tileMap = TileMap()
		var sampleSize = fullImageSampleSize
		var xTiles = 1
		var yTiles = 1
		while (true) {
			var sTileWidth = sWidth() / xTiles
			var sTileHeight = sHeight() / yTiles
			var subTileWidth = sTileWidth / sampleSize
			var subTileHeight = sTileHeight / sampleSize
			// More tiles stop helping once xTiles + 1 reaches the limit, so an impossible limit ends the search
			while ((subTileWidth + xTiles + 1 > maxTileDimensions.x && xTiles + 1 < maxTileDimensions.x) ||
				(subTileWidth > width * 1.25 && sampleSize < fullImageSampleSize && subTileWidth > MIN_TILE_SIDE)
			) {
				xTiles += 1
				sTileWidth = sWidth() / xTiles
				subTileWidth = sTileWidth / sampleSize
			}
			while ((subTileHeight + yTiles + 1 > maxTileDimensions.y && yTiles + 1 < maxTileDimensions.y) ||
				(subTileHeight > height * 1.25 && sampleSize < fullImageSampleSize && subTileHeight > MIN_TILE_SIDE)
			) {
				yTiles += 1
				sTileHeight = sHeight() / yTiles
				subTileHeight = sTileHeight / sampleSize
			}
			val pixelCap = maxTilePixels
			if (pixelCap > 0) {
				while (subTileWidth.toLong() * subTileHeight > pixelCap) {
					val canSplitHeight = sHeight() / (yTiles + 1) / sampleSize >= MIN_TILE_SIDE
					val canSplitWidth = sWidth() / (xTiles + 1) / sampleSize >= MIN_TILE_SIDE
					if (canSplitHeight && (subTileHeight >= subTileWidth || !canSplitWidth)) {
						yTiles += 1
						sTileHeight = sHeight() / yTiles
						subTileHeight = sTileHeight / sampleSize
					} else if (canSplitWidth) {
						xTiles += 1
						sTileWidth = sWidth() / xTiles
						subTileWidth = sTileWidth / sampleSize
					} else {
						break
					}
				}
			}
			// Tile origins on multiples of 16 source pixels let the JPEG decoder decode every tile straight
			// into its bitmap (MCU aligned crop == tile, no staging buffer or row copy).
			val alignedW = alignTileSide(sTileWidth, xTiles, sWidth(), sampleSize, maxTileDimensions.x)
			val alignedH = alignTileSide(sTileHeight, yTiles, sHeight(), sampleSize, maxTileDimensions.y)
			if (pixelCap <= 0 || (alignedW / sampleSize).toLong() * (alignedH / sampleSize) <= pixelCap) {
				sTileWidth = alignedW
				sTileHeight = alignedH
			}
			val tileGrid = ArrayList<Tile>(xTiles * yTiles)
			for (x in 0 until xTiles) {
				for (y in 0 until yTiles) {
					val tile = Tile()
					tile.sampleSize = sampleSize
					tile.isVisible = sampleSize == fullImageSampleSize
					tile.sRect.set(
						x * sTileWidth,
						y * sTileHeight,
						if (x == xTiles - 1) sWidth() else (x + 1) * sTileWidth,
						if (y == yTiles - 1) sHeight() else (y + 1) * sTileHeight,
					)
					tile.vRect.set(0, 0, 0, 0)
					tile.fileSRect.set(tile.sRect)
					tileGrid.add(tile)
				}
			}
			checkNotNull(tileMap)[sampleSize] = tileGrid
			sampleSize /= if (sampleSize == 1) {
				break
			} else {
				2
			}
		}
	}

	/**
	 * Rounds a tile side up to a multiple of [TILE_ALIGNMENT] when that keeps the decoded tile within
	 * [maxSub] and leaves a last tile of at least [TILE_ALIGNMENT] pixels; otherwise returns [tile] unchanged.
	 */
	private fun alignTileSide(tile: Int, tiles: Int, total: Int, sampleSize: Int, maxSub: Int): Int {
		if (tiles <= 1 || tile < TILE_ALIGNMENT * 2) return tile
		val up = (tile + TILE_ALIGNMENT - 1) / TILE_ALIGNMENT * TILE_ALIGNMENT
		if (up == tile) return tile
		if (up / sampleSize + tiles + 1 > maxSub) return tile
		if ((tiles - 1).toLong() * up > total - TILE_ALIGNMENT) return tile
		return up
	}

	public fun viewToSourceCoord(vx: Float, vy: Float, sTarget: PointF): PointF? {
		if (vTranslate == null) {
			return null
		}
		sTarget[viewToSourceX(vx)] = viewToSourceY(vy)
		return sTarget
	}

	private fun sourceToViewX(sx: Float): Float {
		return sx * scale + (vTranslate ?: return Float.NaN).x
	}

	private fun sourceToViewY(sy: Float): Float {
		return sy * scale + (vTranslate ?: return Float.NaN).y
	}

	public fun sourceToViewCoord(sxy: PointF): PointF? = sourceToViewCoord(sxy.x, sxy.y, PointF())

	public fun sourceToViewCoord(sx: Float, sy: Float): PointF? = sourceToViewCoord(sx, sy, PointF())

	@CheckResult
	public fun sourceToViewCoord(sxy: PointF, vTarget: PointF): PointF? = sourceToViewCoord(sxy.x, sxy.y, vTarget)

	@CheckResult
	public fun sourceToViewCoord(sx: Float, sy: Float, vTarget: PointF): PointF? {
		if (vTranslate == null) {
			return null
		}
		vTarget[sourceToViewX(sx)] = sourceToViewY(sy)
		return vTarget
	}

	private fun sourceToViewRect(sRect: Rect, vTarget: Rect) {
		// TILE SEAM FIX: use floor() for left/top, ceil() for right/bottom.
		//
		// Previously all four edges used .toInt() which is floor(). When two adjacent
		// tiles share a boundary that maps to e.g. 511.9, both edges round DOWN to 511
		// and the 1-pixel gap between them exposes the coarser base-layer tile beneath —
		// causing a 1-px dark or tinted bar at every tile junction on tall strip images.
		//
		// Correct approach: the left/top edge of a tile should never start AFTER its
		// source position (floor), and the right/bottom edge should never end BEFORE its
		// source position (ceil). This guarantees pixel-perfect coverage with no gaps
		// and at most 1-pixel overlap between adjacent tiles (which is harmless; the
		// overlapping pixel is drawn twice with identical content).
		vTarget.set(
			floor(sourceToViewX(sRect.left.toFloat())).toInt(),
			floor(sourceToViewY(sRect.top.toFloat())).toInt(),
			ceil(sourceToViewX(sRect.right.toFloat())).toInt(),
			ceil(sourceToViewY(sRect.bottom.toFloat())).toInt(),
		)
	}

	private fun viewToSourceX(vx: Float): Float {
		return (vx - (vTranslate ?: return Float.NaN).x) / scale
	}

	private fun viewToSourceY(vy: Float): Float {
		return (vy - (vTranslate ?: return Float.NaN).y) / scale
	}

	public fun bindToLifecycle(owner: LifecycleOwner) {
		owner.lifecycle.addObserver(ClearingLifecycleObserver(this))
	}

	internal fun cancelCoroutineScope() {
		coroutineScope.cancel()
	}

	private fun reset(isNewImage: Boolean) {
		scale = 0f
		scaleStart = 0f
		vTranslate = null
		vTranslateStart = null
		vTranslateBefore = null
		pendingScale = 0f
		sPendingCenter = null
		sRequestedCenter = null
		isZooming = false
		isPanning = false
		isQuickScaling = false
		touchEventDelegate.reset()
		fullImageSampleSize = 0
		vCenterStart = null
		vDistStart = 0f
		quickScaleLastDistance = 0f
		quickScaleMoved = false
		quickScaleSCenter = null
		quickScaleVLastPoint = null
		quickScaleVStart = null
		anim = null
		satTemp = null
		matrix2 = null
		sRect = null
		settledScaler?.release() // the overlay belongs to the previous image
		if (isNewImage) {
			// A custom minimum belongs to the image it was computed for; keeping it would fit the next
			// image (of another size) to the previous one's scale until the host sets it again.
			_minScale = 0f
			observedBytesPerPixel = 0
			coroutineScope.coroutineContext[Job]?.cancelChildren()
			// BUG 2 FIX: increment generation so any in-flight tile loads are discarded.
			tileGeneration.incrementAndGet()
			uri = null
			// Release the decoder off the main thread: it can only be released once no decode is running
			// on it, and waiting for that here froze scrolling whenever a page was recycled mid-decode.
			val oldDecoder = decoder
			decoder = null
			if (oldDecoder != null) {
				val lock = decoderLock
				TileDecodeDispatcher.cleanup.execute {
					lock.writeLock().lock()
					try {
						oldDecoder.recycle()
					} catch (_: Exception) {
						// nothing left to release
					} finally {
						lock.writeLock().unlock()
					}
				}
			}
			bitmap?.let {
				if (!bitmapIsCached) {
					it.recycle()
				} else {
					onImageEventListeners.onPreviewReleased()
				}
			}
			sWidth = 0
			sHeight = 0
			sOrientation = 0
			sRegion = null
			pRegion = null
			isReadySent = false
			imageLoadedSent = false
			bitmap = null
			bitmapIsPreview = false
			bitmapIsCached = false
		}
		tileMap?.recycleAll()
		tileMap = null
		setGestureDetector(context)
	}

	private fun restoreState(state: ImageViewState) {
		if (state.orientation in VALID_ORIENTATIONS) {
			pendingState = null
			orientation = state.orientation
			pendingScale = state.scale
			sPendingCenter = state.center
			invalidate()
		}
	}

	/**
	 * The rectangle, in this view's own coordinates, inside which tiles are decoded. Defaults to the
	 * view bounds. A host that scrolls this view inside a larger container (a webtoon list) overrides
	 * it to be the visible part of the container plus a prefetch margin, so tiles of a view that is
	 * mostly off-screen are not decoded eagerly.
	 */
	protected open fun computeTileWindow(out: Rect) {
		out.set(0, 0, width, height)
	}

	/**
	 * Extra margin, in view pixels, around [computeTileWindow] inside which an already decoded tile
	 * is kept (not newly loaded). Hysteresis: stops tiles at the window edge from being evicted and
	 * re-decoded on every small scroll.
	 */
	protected open val tileKeepSlop: Int
		get() = 0

	private val tileWindowRect = Rect()
	private val strictSRect = RectF()
	private val loadSRect = RectF()
	private val keepSRect = RectF()

	private fun viewRectToSource(
		left: Float,
		top: Float,
		right: Float,
		bottom: Float,
		out: RectF,
	) {
		out.set(viewToSourceX(left), viewToSourceY(top), viewToSourceX(right), viewToSourceY(bottom))
	}

	@JvmSynthetic
	internal fun refreshRequiredTiles(load: Boolean) {
		val decoder = decoder ?: return
		val tiles = tileMap?.values ?: return
		val sampleSize = minOf(fullImageSampleSize, calculateInSampleSize(scale))

		viewRectToSource(0f, 0f, width.toFloat(), height.toFloat(), strictSRect)
		computeTileWindow(tileWindowRect)
		val w = tileWindowRect
		viewRectToSource(w.left.toFloat(), w.top.toFloat(), w.right.toFloat(), w.bottom.toFloat(), loadSRect)
		val slop = tileKeepSlop.toFloat()
		viewRectToSource(w.left - slop, w.top - slop, w.right + slop, w.bottom + slop, keepSRect)
		val now = SystemClock.uptimeMillis()
		// While the host is scrolling too fast to read, only the base layer is (re)loaded: detail tiles
		// for content that is flying past would be decoded, drawn for a frame or two and thrown away.
		val deferDetail = load && isTileLoadingDeferred()

		// Two passes so that tiles on screen are queued ahead of prefetch tiles (the pool is FIFO).
		for (value in tiles) {
			for (tile in value) {
				refreshTile(tile, sampleSize, now)
				if (load && tile.isVisible && tile.needsLoad(sampleSize) &&
					(!deferDetail || tile.sampleSize == fullImageSampleSize)
				) {
					loadTile(decoder, tile)
				}
			}
		}
		// Decoders whose regions are costly (WebP, PNG) skip off-screen prefetch: those tiles stay in the
		// low-resolution base layer until they are scrolled into view.
		// When the load window is the view itself (pager views) every tile it touches is already handled by
		// the visible pass above, so this scan could not find anything.
		val windowIsView = w.left == 0 && w.top == 0 && w.right == width && w.bottom == height
		if (load && !deferDetail && !windowIsView && decoder.isRegionDecodeCheap) {
			TileMemory.beginPass()
			val budget = tileBudgetBytes
			for (value in tiles) {
				for (tile in value) {
					if (!tile.isVisible && tile.needsLoad(sampleSize) && tile.intersects(loadSRect) &&
						TileMemory.tryReserve(estimatedBytes(tile), budget)
					) {
						loadTile(decoder, tile)
					}
				}
			}
		}
	}

	/** Whether decoding of detail tiles is postponed right now (see [refreshRequiredTiles]). */
	protected open fun isTileLoadingDeferred(): Boolean = false

	/** Bytes per pixel of the tiles this view really decodes (2 for RGB_565, 4 for ARGB_8888); 0 = unknown yet. */
	@Volatile
	private var observedBytesPerPixel = 0

	private fun estimatedBytes(tile: Tile): Long {
		val step = (tile.sampleSize * downSampling).coerceAtLeast(1)
		val bpp = observedBytesPerPixel.takeIf { it > 0 } ?: BYTES_PER_PIXEL.toInt()
		return tile.sRect.width().toLong() / step * (tile.sRect.height().toLong() / step) * bpp
	}

	/** Memory held by this view's tile bitmaps. */
	internal fun residentTileBytes(): Long {
		var total = 0L
		val map = tileMap ?: return 0L
		for (layer in map.values) {
			for (tile in layer) total += tile.byteCount
		}
		return total
	}

	/** Adds the tiles that may be evicted to free memory: decoded, off screen, not the base layer. */
	internal fun collectEvictableTiles(out: MutableList<Tile>) {
		val map = tileMap ?: return
		for (layer in map.values) {
			for (tile in layer) {
				if (tile.bitmap != null && !tile.isVisible && tile.sampleSize != fullImageSampleSize) out.add(tile)
			}
		}
	}

	/** Updates the eviction / visibility state of [tile] for the current target [sampleSize]. */
	private fun refreshTile(
		tile: Tile,
		sampleSize: Int,
		now: Long,
	) {
		if (tile.sampleSize < sampleSize || (tile.sampleSize > sampleSize && tile.sampleSize != fullImageSampleSize)) {
			tile.recycle()
		}
		if (tile.sampleSize == sampleSize) {
			if (tile.sampleSize == fullImageSampleSize) {
				// The base layer is always resident; it is never windowed or evicted.
				tile.isVisible = true
			} else if (tile.intersects(strictSRect)) {
				tile.isVisible = true
			} else {
				tile.isVisible = false
				if (!tile.intersects(keepSRect)) {
					tile.recycle()
				}
			}
		} else if (tile.sampleSize == fullImageSampleSize) {
			tile.isVisible = true
		}
		if (tile.isVisible || tile.intersects(keepSRect)) tile.lastUsed = now
	}

	private fun invalidateTiles() {
		// BUG 2 FIX: increment generation before triggering new tile loads.
		// Any in-flight coroutines from the previous generation will see the
		// mismatch and discard their bitmaps rather than storing them.
		tileGeneration.incrementAndGet()
		tileMap?.invalidateAll()
		decoder?.let { _ ->
			_downSampling = downSampling
			refreshRequiredTiles(load = true)
			onDownSamplingChanged()
		} ?: uri?.let {
			loadBitmap(it, preview = false)
		} ?: run {
			_downSampling = downSampling
			onDownSamplingChanged()
		}
	}

	private fun calculateInSampleSize(scale: Float): Int {
		@Suppress("NAME_SHADOWING")
		var scale = scale
		if (minimumTileDpi > 0) {
			val metrics = resources.displayMetrics
			val averageDpi = (metrics.xdpi + metrics.ydpi) / 2
			scale *= minimumTileDpi / averageDpi
		}
		val reqWidth = (sWidth() * scale).toInt()
		val reqHeight = (sHeight() * scale).toInt()

		var inSampleSize = 1
		if (reqWidth == 0 || reqHeight == 0) {
			return 32
		}
		if (isTightSampling) {
			val ratio = minOf(sHeight().toFloat() / reqHeight, sWidth().toFloat() / reqWidth)
			var tight = 1
			while (tight < MAX_SAMPLE_SIZE && tight * 2 <= ratio) {
				tight *= 2
			}
			return tight
		}
		if (sHeight() > reqHeight || sWidth() > reqWidth) {
			val heightRatio = (sHeight().toFloat() / reqHeight.toFloat()).roundToInt()
			val widthRatio = (sWidth().toFloat() / reqWidth.toFloat()).roundToInt()
			inSampleSize = min(heightRatio, widthRatio)
		}

		var power = 1
		while (power * 2 < inSampleSize) {
			power *= 2
		}
		return power
	}

	@JvmSynthetic
	internal fun minScale(): Float {
		val vPadding = paddingBottom + paddingTop
		val hPadding = paddingLeft + paddingRight
		return when {
			minimumScaleType == SCALE_TYPE_CENTER_CROP || minimumScaleType == SCALE_TYPE_START -> {
				maxOf((width - hPadding) / sWidth().toFloat(), (height - vPadding) / sHeight().toFloat())
			}

			minimumScaleType == SCALE_TYPE_CUSTOM && _minScale > 0 -> {
				_minScale
			}

			else -> {
				minOf((width - hPadding) / sWidth().toFloat(), (height - vPadding) / sHeight().toFloat())
			}
		}
	}

	@JvmSynthetic
	internal fun sWidth(): Int {
		val rotation: Int = getRequiredRotation()
		return if (rotation == 90 || rotation == 270) {
			sHeight
		} else {
			sWidth
		}
	}

	@JvmSynthetic
	internal fun sHeight(): Int {
		val rotation: Int = getRequiredRotation()
		return if (rotation == 90 || rotation == 270) {
			sWidth
		} else {
			sHeight
		}
	}

	@AnyThread
	private fun getRequiredRotation(): Int = if (orientation == ORIENTATION_USE_EXIF) {
		sOrientation
	} else {
		orientation
	}

	@Synchronized
	private fun onTileLoaded() {
		checkReady()
		checkImageLoaded()
		if (isBaseLayerReady() && bitmap != null) {
			if (!bitmapIsCached) {
				bitmap?.recycle()
			}
			bitmap = null
			if (bitmapIsCached) {
				onImageEventListeners.onPreviewReleased()
			}
			bitmapIsPreview = false
			bitmapIsCached = false
		}
		invalidate()
	}

	private fun loadBitmap(source: Uri, preview: Boolean) {
		coroutineScope.launch {
			try {
				val bitmap = async {
					runInterruptible(backgroundDispatcher) {
						bitmapDecoderFactory.make().decode(context, source, downSampling)
					}
				}
				// EXIF is only consulted for ORIENTATION_USE_EXIF; reading it costs a file open + parse
				// (and a zip directory parse for archive sources) per page.
				val orientation = if (!preview && this@SubsamplingScaleImageView.orientation == ORIENTATION_USE_EXIF) {
					async {
						runInterruptible(backgroundDispatcher) {
							getExifOrientation(context, source)
						}
					}
				} else {
					null
				}
				if (preview) {
					onPreviewLoaded(bitmap.await())
				} else {
					onImageLoaded(bitmap.await(), orientation?.await() ?: ORIENTATION_0, false)
				}
			} catch (e: CancellationException) {
				throw e
			} catch (error: Throwable) {
				SsivLog.e(TAG, "Failed to load bitmap", error)
				if (preview) {
					onImageEventListeners.onPreviewLoadError(error)
				} else {
					onImageEventListeners.onImageLoadError(error)
				}
			}
		}
	}

	private fun initTiles(decoderFactory: DecoderFactory<out ImageRegionDecoder>, source: Uri) {
		coroutineScope.launch {
			// Kept local until the init is done: a field written from the background thread could be
			// replaced by (or recycled with) a cancelled init of the previous image on a fast page change,
			// leaving this view with the wrong image's decoder.
			var created: ImageRegionDecoder? = null
			try {
				val exifOrientation = if (this@SubsamplingScaleImageView.orientation == ORIENTATION_USE_EXIF) {
					async {
						runInterruptible(backgroundDispatcher) {
							getExifOrientation(context, source)
						}
					}
				} else {
					null
				}
				val (newDecoder, size) = runInterruptible(backgroundDispatcher) {
					val made = decoderFactory.make()
					created = made
					val dimensions = made.init(context, source)
					var sWidth = dimensions.x
					var sHeight = dimensions.y
					sRegion?.also {
						it.left = it.left.coerceAtLeast(0)
						it.top = it.top.coerceAtLeast(0)
						it.right = it.right.coerceAtMost(sWidth)
						it.bottom = it.bottom.coerceAtMost(sHeight)
						sWidth = it.width()
						sHeight = it.height()
					}
					made to (sWidth to sHeight)
				}
				val orientation = exifOrientation?.await() ?: ORIENTATION_0
				created = null // handed over to the view
				onTilesInited(newDecoder, size.first, size.second, orientation)
			} catch (e: CancellationException) {
				discardDecoder(created)
				throw e
			} catch (error: Throwable) {
				discardDecoder(created)
				onImageEventListeners.onImageLoadError(error)
			}
		}
	}

	/** Releases a decoder that was never handed to the view, off the main thread. */
	private fun discardDecoder(unused: ImageRegionDecoder?) {
		if (unused == null) return
		TileDecodeDispatcher.cleanup.execute {
			try {
				unused.recycle()
			} catch (_: Exception) {
				// nothing left to release
			}
		}
	}

	private fun loadTile(decoder: ImageRegionDecoder, tile: Tile) {
		tile.isLoading = true
		// Capture generation, downSampling and the tile epoch at launch. If the generation or
		// downSampling changes while this coroutine runs, the bitmap is stale and is discarded; if the
		// tile was evicted (epoch bumped by Tile.recycle) it is discarded without touching the tile's
		// flags, which already belong to a newer load.
		val capturedGeneration = tileGeneration.get()
		val capturedDownSampling = downSampling
		val capturedEpoch = tile.epoch
		coroutineScope.launch {
			// Written by the decode thread. If this coroutine is cancelled while a decode is running (a page
			// recycled mid-decode) the decode still completes and its result would otherwise be dropped
			// without being recycled, i.e. held in native memory until a GC happens to run.
			var produced: Bitmap? = null
			try {
				if (decoder.isReady) {
					runInterruptible(backgroundDispatcher) {
						if (tile.epoch != capturedEpoch) return@runInterruptible
						decoderLock.readLock().lock()
						try {
							if (decoder.isReady && tile.epoch == capturedEpoch) {
								// File-coordinate rect for this tile, accounting for image rotation. downSampling is captured
								// in the closure: reading it at decode time would race with applyDownSampling().
								fileSRect(tile.sRect, tile.fileSRect)
								sRegion?.let { tile.fileSRect.offset(it.left, it.top) }
								produced = decoder.decodeRegion(tile.fileSRect, tile.sampleSize * capturedDownSampling).also {
									// Upload the texture now, on this thread, for tiles that are on screen, instead of on the
									// render thread during the first frame that draws them (a visible hitch).
									if (tile.isVisible) it.prepareToDraw()
								}
							}
						} finally {
							decoderLock.readLock().unlock()
						}
					}
				}
				val decodedBitmap: Bitmap? = produced
				produced = null

				if (tile.epoch != capturedEpoch) {
					decodedBitmap?.recycle()
					return@launch
				}
				if (tileGeneration.get() == capturedGeneration) {
					// Capture the old bitmap BEFORE overwriting, then recycle it AFTER
					// onTileLoaded() so the current draw frame can finish safely.
					val oldBitmap = tile.bitmap
					tile.bitmap = decodedBitmap
					if (decodedBitmap != null) {
						val px = decodedBitmap.width.toLong() * decodedBitmap.height
						if (px > 0) observedBytesPerPixel = (decodedBitmap.byteCount / px).toInt()
					}
					tile.isValid = true
					tile.isLoading = false
					tile.failCount = 0
					onTileLoaded()
					oldBitmap?.recycle()
					TileMemory.enforce(tileBudgetBytes)
				} else {
					// Decoded at a stale downSampling level: discard, requeue on the next refresh and
					// redraw so the view re-evaluates its tile state instead of staying black.
					decodedBitmap?.recycle()
					tile.isLoading = false
					tile.isValid = false
					invalidate()
				}
			} catch (e: CancellationException) {
				produced?.recycle()
				if (tile.epoch == capturedEpoch) tile.isLoading = false
				throw e
			} catch (error: Throwable) {
				produced?.recycle()
				if (tile.epoch == capturedEpoch) {
					tile.isLoading = false
					tile.failCount++
					tile.failedAt = SystemClock.uptimeMillis()
				}
				SsivLog.w(TAG, "tile load failed: ${tile.sRect}", error)
				onImageEventListeners.onTileLoadError(error)
			}
		}
	}

	@Synchronized
	private fun onTilesInited(decoder: ImageRegionDecoder, sWidth: Int, sHeight: Int, sOrientation: Int) {
		if ((sWidth > 0) && (this.sHeight > 0) && (this.sWidth != sWidth || this.sHeight != sHeight)) {
			reset(false)
			if (!bitmapIsCached) {
				bitmap?.recycle()
			}
			bitmap = null
			if (bitmapIsCached) {
				onImageEventListeners.onPreviewReleased()
			}
			bitmapIsPreview = false
			bitmapIsCached = false
		}
		this.decoder = decoder
		this.sWidth = sWidth
		this.sHeight = sHeight
		this.sOrientation = sOrientation
		SsivLog.d(TAG) {
			"tiles init ${sWidth}x$sHeight region=$sRegion orientation=$sOrientation decoder=${decoder.javaClass.simpleName}"
		}
		checkReady()
		if (!checkImageLoaded() && maxTileWidth > 0 && maxTileWidth != TILE_SIZE_AUTO &&
			maxTileHeight > 0 && maxTileHeight != TILE_SIZE_AUTO && width > 0 && height > 0
		) {
			initialiseBaseLayer(Point(maxTileWidth, maxTileHeight))
		}
		invalidate()
		requestLayout()
	}

	@Synchronized
	private fun onPreviewLoaded(previewBitmap: Bitmap) {
		if (bitmap != null || imageLoadedSent) {
			previewBitmap.recycle()
			return
		}
		bitmap = pRegion?.let {
			Bitmap.createBitmap(previewBitmap, it.left, it.top, it.width(), it.height())
		} ?: previewBitmap
		bitmapIsPreview = true
		if (checkReady()) {
			invalidate()
			requestLayout()
		}
	}

	private fun isBaseLayerReady(): Boolean {
		if (bitmap != null && !bitmapIsPreview) {
			return true
		} else if (tileMap != null) {
			tileMap?.get(fullImageSampleSize)?.forEach { tile ->
				if (tile.bitmap == null) {
					return false
				}
			} ?: return false
			return true
		}
		return false
	}

	@AnyThread
	private fun fileSRect(sRect: Rect, target: Rect) {
		when (getRequiredRotation()) {
			ORIENTATION_0 -> target.set(sRect)

			ORIENTATION_90 -> target[sRect.top, sHeight - sRect.right, sRect.bottom] = sHeight - sRect.left

			ORIENTATION_180 -> target[sWidth - sRect.right, sHeight - sRect.bottom, sWidth - sRect.left] =
				sHeight - sRect.top

			else -> target[sWidth - sRect.bottom, sRect.left, sWidth - sRect.top] = sRect.right
		}
	}

	@Synchronized
	private fun onImageLoaded(bitmap: Bitmap, sOrientation: Int, bitmapIsCached: Boolean) {
		if (sWidth > 0 && sHeight > 0 && (sWidth != bitmap.width * downSampling || sHeight != bitmap.height * downSampling)) {
			reset(false)
		}
		this.bitmap?.let { oldBitmap ->
			if (this.bitmapIsCached) {
				onImageEventListeners.onPreviewReleased()
			} else {
				oldBitmap.recycle()
			}
		}
		bitmapIsPreview = false
		this.bitmapIsCached = bitmapIsCached
		this.bitmap = bitmap
		val isDownsamplingChanged = _downSampling != downSampling
		_downSampling = downSampling
		sWidth = bitmap.fullWidth()
		sHeight = bitmap.fullHeight()
		this.sOrientation = sOrientation
		if (isDownsamplingChanged) {
			onDownSamplingChanged()
		}
		val ready = checkReady()
		val imageLoaded = checkImageLoaded()
		if (ready || imageLoaded) {
			invalidate()
			requestLayout()
		}
	}

	private fun checkReady(): Boolean {
		val ready = width > 0 && height > 0 && sWidth > 0 && sHeight > 0 && (bitmap != null || isBaseLayerReady())
		if (!isReadySent && ready) {
			preDraw()
			// The first scale exists only now (preDraw fits the image to the view). The refresh made when
			// the base layer was set up ran with scale 0, so it asked for no detail tiles and nothing else
			// would until the next touch or redraw: the page stayed as blurry as its base layer.
			refreshRequiredTiles(load = true)
			isReadySent = true
			SsivLog.d(TAG) {
				"ready ${sWidth}x$sHeight scale=$scale view=${width}x$height region=$sRegion " +
					"tiled=${tileMap != null} baseSample=$fullImageSampleSize orientation=$sOrientation"
			}
			onReady()
			onImageEventListeners.onReady()
		}
		return ready
	}

	private fun checkImageLoaded(): Boolean {
		val imageLoaded: Boolean = isBaseLayerReady()
		if (!imageLoadedSent && imageLoaded) {
			preDraw()
			imageLoadedSent = true
			SsivLog.d(TAG) { "image loaded ${sWidth}x$sHeight" }
			onImageLoaded()
			onImageEventListeners.onImageLoaded()
		}
		return imageLoaded
	}

	private fun sendStateChanged(oldScale: Float, oldVTranslate: PointF, origin: Int) {
		onStateChangedListener?.run {
			if (scale != oldScale) {
				@Suppress("DEPRECATION")
				onScaleChanged(scale, origin)
				onScaleChanged(this@SubsamplingScaleImageView, scale, origin)
			}
			if (vTranslate != oldVTranslate) {
				val center = getCenter()
				if (center != null) {
					@Suppress("DEPRECATION")
					onCenterChanged(center, origin)
					onCenterChanged(this@SubsamplingScaleImageView, center, origin)
				}
			}
		}
	}

	@JvmSynthetic
	internal fun fitToBounds(center: Boolean, sat: ScaleAndTranslate) {
		@Suppress("NAME_SHADOWING")
		var center = center
		if (panLimit == PAN_LIMIT_OUTSIDE && isReady) {
			center = false
		}
		val vTranslate = sat.vTranslate
		val scale: Float = limitedScale(sat.scale)
		val scaleWidth = scale * sWidth()
		val scaleHeight = scale * sHeight()
		when {
			panLimit == PAN_LIMIT_CENTER && isReady -> {
				vTranslate.x = vTranslate.x.coerceAtLeast(width / 2f - scaleWidth)
				vTranslate.y = vTranslate.y.coerceAtLeast(height / 2f - scaleHeight)
			}

			center -> {
				vTranslate.x = vTranslate.x.coerceAtLeast(width - scaleWidth)
				vTranslate.y = vTranslate.y.coerceAtLeast(height - scaleHeight)
			}

			else -> {
				vTranslate.x = vTranslate.x.coerceAtLeast(-scaleWidth)
				vTranslate.y = vTranslate.y.coerceAtLeast(-scaleHeight)
			}
		}

		val xPaddingRatio =
			if (paddingLeft > 0 || paddingRight > 0) paddingLeft / (paddingLeft + paddingRight).toFloat() else 0.5f
		val yPaddingRatio =
			if (paddingTop > 0 || paddingBottom > 0) paddingTop / (paddingTop + paddingBottom).toFloat() else 0.5f
		val maxTx: Float
		val maxTy: Float
		when {
			panLimit == PAN_LIMIT_CENTER && isReady -> {
				maxTx = (width / 2f).coerceAtLeast(0f)
				maxTy = (height / 2f).coerceAtLeast(0f)
			}

			center -> {
				maxTx = ((width - scaleWidth) * xPaddingRatio).coerceAtLeast(0f)
				maxTy = ((height - scaleHeight) * yPaddingRatio).coerceAtLeast(0f)
			}

			else -> {
				maxTx = width.toFloat().coerceAtLeast(0f)
				maxTy = height.toFloat().coerceAtLeast(0f)
			}
		}
		vTranslate.x = vTranslate.x.coerceAtMost(maxTx)
		vTranslate.y = vTranslate.y.coerceAtMost(maxTy)
		sat.scale = scale
	}

	@JvmSynthetic
	internal fun limitedScale(targetScale: Float): Float {
		// The fit scale wins when a stale maximum (left by the previous page of a reused view) is below it:
		// the page must never be drawn smaller than its fit, with bars all around.
		val min = minScale()
		// Before the image size is known the fit is Infinity or NaN: the maximum alone limits then, as before.
		if (!min.isFinite()) return minOf(maxScale, maxOf(min, targetScale))
		return maxOf(min, minOf(maxScale, targetScale))
	}

	@JvmSynthetic
	internal fun doubleTapZoom(sCenter: PointF, vFocus: PointF) {
		if (!isDoubleTapZoomEnabled) return
		if (!isPanEnabled) {
			sRequestedCenter?.let {
				sCenter.x = it.x
				sCenter.y = it.y
			} ?: run {
				sCenter.x = sWidth() / 2f
				sCenter.y = sHeight() / 2f
			}
		}
		val stages = doubleTapZoomStages
		val zoomIn: Boolean
		val targetScale: Float
		if (stages != null && stages.isNotEmpty()) {
			// Next stage above the current scale; none left means back to the minimum.
			var next = 0f
			// When the fit scale is above maxScale the fit scale wins, so the range is never empty
			val lowest = minScale()
			val highest = maxOf(maxScale, lowest)
			for (stage in stages) {
				val level = stage.coerceIn(lowest, highest)
				if (level > scale * STAGE_MARGIN) {
					next = level
					break
				}
			}
			zoomIn = next > 0f
			targetScale = if (zoomIn) next else minScale()
		} else {
			val doubleTapZoomScale = doubleTapZoomScale.coerceAtMost(maxScale)
			zoomIn = scale <= doubleTapZoomScale * 0.9 || scale == _minScale
			targetScale = if (zoomIn) doubleTapZoomScale else minScale()
		}
		when {
			doubleTapZoomStyle == ZOOM_FOCUS_CENTER_IMMEDIATE -> {
				setScaleAndCenter(targetScale, sCenter)
			}

			doubleTapZoomStyle == ZOOM_FOCUS_CENTER || !zoomIn || !isPanEnabled -> {
				AnimationBuilder(this, targetScale, sCenter).withInterruptible(false)
					.withDuration(doubleTapZoomDuration.toLong())
					.withOrigin(ORIGIN_DOUBLE_TAP_ZOOM).start()
			}

			doubleTapZoomStyle == ZOOM_FOCUS_FIXED -> {
				AnimationBuilder(this, targetScale, sCenter, vFocus).withInterruptible(false)
					.withDuration(doubleTapZoomDuration.toLong())
					.withOrigin(ORIGIN_DOUBLE_TAP_ZOOM).start()
			}
		}
		invalidate()
	}

	private fun vTranslateForSCenter(sCenterX: Float, sCenterY: Float, scale: Float): PointF {
		val vxCenter = paddingLeft + (width - paddingRight - paddingLeft) / 2
		val vyCenter = paddingTop + (height - paddingBottom - paddingTop) / 2
		if (satTemp == null) {
			satTemp = ScaleAndTranslate(0f, PointF(0f, 0f))
		}
		satTemp!!.scale = scale
		satTemp!!.vTranslate[vxCenter - sCenterX * scale] = vyCenter - sCenterY * scale
		fitToBounds(true, satTemp!!)
		return satTemp!!.vTranslate
	}

	@JvmSynthetic
	internal fun limitedSCenter(sCenterX: Float, sCenterY: Float, scale: Float, sTarget: PointF) = sTarget.also { target ->
		val vTranslate: PointF = vTranslateForSCenter(sCenterX, sCenterY, scale)
		val vxCenter = paddingLeft + (width - paddingRight - paddingLeft) / 2
		val vyCenter = paddingTop + (height - paddingBottom - paddingTop) / 2
		val sx = (vxCenter - vTranslate.x) / scale
		val sy = (vyCenter - vTranslate.y) / scale
		target.set(sx, sy)
	}

	@JvmSynthetic
	internal fun fitToBounds(center: Boolean) {
		var init = false
		if (vTranslate == null) {
			init = true
			vTranslate = PointF(0f, 0f)
		}
		if (satTemp == null) {
			satTemp = ScaleAndTranslate(0f, PointF(0f, 0f))
		}
		satTemp!!.scale = scale
		satTemp!!.vTranslate.set(vTranslate!!)
		fitToBounds(center, satTemp!!)
		scale = satTemp!!.scale
		vTranslate!!.set(satTemp!!.vTranslate)
		if (init && minimumScaleType != SCALE_TYPE_START) {
			vTranslate!!.set(vTranslateForSCenter(sWidth() / 2f, sHeight() / 2f, scale))
		}
	}

	private fun preDraw() {
		if (width == 0 || height == 0 || sWidth <= 0 || sHeight <= 0) {
			return
		}

		val pendingCenter = sPendingCenter
		if (pendingCenter != null && pendingScale != null) {
			scale = pendingScale ?: 1f
			if (vTranslate == null) {
				vTranslate = PointF()
			}
			checkNotNull(vTranslate).set(
				(width / 2f) - (scale * pendingCenter.x),
				(height / 2f) - (scale * pendingCenter.y),
			)
			sPendingCenter = null
			pendingScale = null
			fitToBounds(true)
			refreshRequiredTiles(load = true)
		}

		fitToBounds(false)
	}

	private fun processAnimation() {
		val animation = anim
		if (animation?.vFocusStart == null) {
			return
		}
		val scaleBefore = scale
		if (vTranslateBefore == null) {
			vTranslateBefore = PointF(0f, 0f)
		}
		vTranslateBefore!!.set(vTranslate!!)
		var scaleElapsed = SystemClock.uptimeMillis() - animation.time
		val finished = scaleElapsed > animation.duration
		scaleElapsed = min(scaleElapsed, animation.duration)
		scale = animation.interpolate(
			scaleElapsed,
			animation.scaleStart,
			animation.scaleEnd - animation.scaleStart,
		)

		val vFocusNowX: Float = animation.interpolate(
			scaleElapsed,
			animation.vFocusStart.x,
			animation.vFocusEnd.x - animation.vFocusStart.x,
		)
		val vFocusNowY: Float = animation.interpolate(
			scaleElapsed,
			animation.vFocusStart.y,
			animation.vFocusEnd.y - animation.vFocusStart.y,
		)
		vTranslate?.run {
			x -= sourceToViewX(animation.sCenterEnd.x) - vFocusNowX
			y -= sourceToViewY(animation.sCenterEnd.y) - vFocusNowY
		}

		fitToBounds(finished || animation.scaleStart == animation.scaleEnd)
		sendStateChanged(scaleBefore, vTranslateBefore!!, animation.origin)
		refreshRequiredTiles(load = finished)
		if (finished) {
			try {
				animation.listener?.onComplete()
			} catch (e: Exception) {
				SsivLog.w(TAG, "Error thrown by animation listener", e)
			}
			anim = null
		}
		invalidate()
	}

	public fun getState(): ImageViewState? {
		return if (vTranslate != null && sWidth > 0 && sHeight > 0) {
			val center = getCenter() ?: return null
			ImageViewState(scale, center.x, center.y, orientation)
		} else {
			null
		}
	}

	public fun setScaleAndCenter(scale: Float, sCenter: PointF) {
		anim = null
		pendingScale = scale
		sPendingCenter = sCenter
		sRequestedCenter = sCenter
		invalidate()
	}

	public fun animateScaleAndCenter(scale: Float, sCenter: PointF): AnimationBuilder? = if (isReady) {
		AnimationBuilder(this, scale, sCenter)
	} else {
		null
	}

	public fun resetScaleAndCenter() {
		anim = null
		pendingScale = limitedScale(0f)
		sPendingCenter = if (isReady) {
			PointF(sWidth() / 2f, sHeight() / 2f)
		} else {
			PointF(0f, 0f)
		}
		invalidate()
	}

	private fun createPaints() {
		if (bitmapPaint == null) {
			bitmapPaint = Paint().apply {
				// FILTER_BITMAP_FLAG: enables bilinear filtering when the bitmap is scaled.
				// This is the most important flag for tile rendering quality — without it,
				// tile edges show nearest-neighbour pixelation during pan and zoom transitions.
				// Note: using Paint(flags) constructor form has a documented quirk on some
				// API levels where flags are not fully propagated; explicit assignment is safer.
				isFilterBitmap = true
				// isDither: Android's ordered (Bayer 4×4) dithering. In HWUI (hardware
				// rendering) this flag is ignored on API 26+. In software rendering it reduces
				// color banding when the tile bitmap is RGB_565 or the target surface is lower
				// than 8-bit per channel. Keeping it true covers the software fallback path.
				isDither = true
				isAntiAlias = true // No effect on drawBitmap, but kept for subclass paint reuse.
				if (colorFilter != null) {
					this.colorFilter = colorFilter
				}
			}
		}
		if ((debugTextPaint == null || debugLinePaint == null) && isDebugDrawingEnabled) {
			debugTextPaint = Paint().apply {
				textSize = px(12).toFloat()
				color = Color.MAGENTA
				style = Paint.Style.FILL
			}
			debugLinePaint = Paint().apply {
				color = Color.MAGENTA
				style = Paint.Style.STROKE
				strokeWidth = px(1).toFloat()
			}
		}
	}

	override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
		val pan = density * 64f
		return when (keyCode) {
			KeyEvent.KEYCODE_ZOOM_IN,
			KeyEvent.KEYCODE_NUMPAD_ADD,
			KeyEvent.KEYCODE_PLUS,
			-> isZoomEnabled && scaleBy(1.4f)

			KeyEvent.KEYCODE_ZOOM_OUT,
			KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
			KeyEvent.KEYCODE_MINUS,
			-> isZoomEnabled && scaleBy(0.6f)

			KeyEvent.KEYCODE_DPAD_UP -> isPanEnabled && isScaled() && panBy(0f, -pan)

			KeyEvent.KEYCODE_DPAD_UP_RIGHT -> isPanEnabled && isScaled() && panBy(pan, -pan)

			KeyEvent.KEYCODE_DPAD_RIGHT -> isPanEnabled && isScaled() && panBy(pan, 0f)

			KeyEvent.KEYCODE_DPAD_DOWN_RIGHT -> isPanEnabled && isScaled() && panBy(pan, pan)

			KeyEvent.KEYCODE_DPAD_DOWN -> isPanEnabled && isScaled() && panBy(0f, pan)

			KeyEvent.KEYCODE_DPAD_DOWN_LEFT -> isPanEnabled && isScaled() && panBy(-pan, pan)

			KeyEvent.KEYCODE_DPAD_LEFT -> isPanEnabled && isScaled() && panBy(-pan, 0f)

			KeyEvent.KEYCODE_DPAD_UP_LEFT -> isPanEnabled && isScaled() && panBy(-pan, -pan)

			KeyEvent.KEYCODE_ESCAPE,
			KeyEvent.KEYCODE_DPAD_CENTER,
			-> isZoomEnabled && isScaled() && scaleBy(0f)

			else -> false
		} || super.onKeyDown(keyCode, event)
	}

	override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
		KeyEvent.KEYCODE_ZOOM_OUT,
		KeyEvent.KEYCODE_ZOOM_IN,
		KeyEvent.KEYCODE_NUMPAD_ADD,
		KeyEvent.KEYCODE_PLUS,
		KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
		KeyEvent.KEYCODE_MINUS,
		-> isZoomEnabled

		KeyEvent.KEYCODE_DPAD_UP,
		KeyEvent.KEYCODE_DPAD_UP_RIGHT,
		KeyEvent.KEYCODE_DPAD_RIGHT,
		KeyEvent.KEYCODE_DPAD_DOWN_RIGHT,
		KeyEvent.KEYCODE_DPAD_DOWN,
		KeyEvent.KEYCODE_DPAD_DOWN_LEFT,
		KeyEvent.KEYCODE_DPAD_LEFT,
		KeyEvent.KEYCODE_DPAD_UP_LEFT,
		-> isPanEnabled && isScaled()

		KeyEvent.KEYCODE_ESCAPE,
		KeyEvent.KEYCODE_DPAD_CENTER,
		-> isZoomEnabled && isScaled()

		else -> super.onKeyUp(keyCode, event)
	}

	override fun onGenericMotionEvent(event: MotionEvent): Boolean {
		if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
			if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
				val withCtrl = event.metaState and KeyEvent.META_CTRL_MASK != 0
				if (withCtrl) {
					if (!isZoomEnabled) {
						return super.onGenericMotionEvent(event)
					}
					val notches = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
					if (notches == 0f) return super.onGenericMotionEvent(event)
					// animateScaleAndCenter wants SOURCE coordinates; one wheel notch is a 10 % step (the old additive
					// step of ~50 hit the min/max scale on the first notch).
					val center = viewToSourceCoord(event.x, event.y) ?: return false
					(animateScaleAndCenter(scale * 1.1f.pow(notches), center) ?: return false)
						.withInterpolator(DecelerateInterpolator())
						.withDuration(resources.getInteger(android.R.integer.config_shortAnimTime).toLong())
						.start()
					return true
				} else if (scale > minScale) {
					if (!isPanEnabled) {
						return super.onGenericMotionEvent(event)
					}
					return panBy(
						dx = event.getAxisValue(MotionEvent.AXIS_HSCROLL) *
							ViewConfigurationCompat.getScaledHorizontalScrollFactor(viewConfig, context),
						dy = -event.getAxisValue(MotionEvent.AXIS_VSCROLL) *
							ViewConfigurationCompat.getScaledVerticalScrollFactor(viewConfig, context),
					)
				}
			}
		}
		return super.onGenericMotionEvent(event)
	}

	private fun px(px: Int): Int = (density * px).toInt()

	private fun isScaled() = scale > minScale

	private fun Bitmap.fullWidth() = width * _downSampling

	private fun Bitmap.fullHeight() = height * _downSampling

	protected open fun onReady(): Unit = Unit

	protected open fun onDownSamplingChanged(): Unit = Unit

	protected open fun onImageLoaded() {}

	public companion object {

		public const val TILE_SIZE_AUTO: Int = Integer.MAX_VALUE

		/** Default for [maxTilePixels]: 3 MP, i.e. 12 MB per ARGB_8888 tile. */
		internal const val DEFAULT_MAX_TILE_PIXELS = 3_145_728

		/** A stage counts as reached once the scale is within this factor of it. */
		private const val STAGE_MARGIN = 1.03f

		private const val BYTES_PER_PIXEL = 4L

		/**
		 * Upper bound, in bytes, for the decoded tile bitmaps of ALL views together that are not on screen
		 * (prefetch and keep zones). Tiles on screen and base layers are exempt. Unlimited by default.
		 */
		@Volatile
		@JvmStatic
		public var tileBudgetBytes: Long = Long.MAX_VALUE

		/** Default for [baseLayerMaxPixels]. */
		internal const val DEFAULT_BASE_LAYER_MAX_PIXELS = 4_000_000

		/** Largest sample size ever chosen; keeps the tile-grid loops bounded. */
		internal const val MAX_SAMPLE_SIZE = 64

		/** Tiles are never split below this many decoded pixels per side by [maxTilePixels]. */
		private const val MIN_TILE_SIDE = 128
		private const val TILE_ALIGNMENT = 16
		internal const val TAG = "SSIV"

		// A custom scaler is only used when every source pixel covers clearly more than one
		// destination pixel; at ~1:1 a bicubic kernel is either a no-op (Catmull-Rom) or a needless blur.
		private const val MIN_SCALER_MAGNIFICATION = 1.001f

		/** Mirror of [MIN_SCALER_MAGNIFICATION] for the downscaler: below this on both axes. */
		private const val MAX_DOWNSCALER_SCALE = 0.999f

		public const val ORIENTATION_USE_EXIF: Int = -1
		public const val ORIENTATION_0: Int = 0
		public const val ORIENTATION_90: Int = 90
		public const val ORIENTATION_180: Int = 180
		public const val ORIENTATION_270: Int = 270

		internal val VALID_ORIENTATIONS = intArrayOf(
			ORIENTATION_0,
			ORIENTATION_90,
			ORIENTATION_180,
			ORIENTATION_270,
			ORIENTATION_USE_EXIF,
		)

		public const val ZOOM_FOCUS_FIXED: Int = 1
		public const val ZOOM_FOCUS_CENTER: Int = 2
		public const val ZOOM_FOCUS_CENTER_IMMEDIATE: Int = 3

		private val VALID_ZOOM_STYLES = ZOOM_FOCUS_FIXED..ZOOM_FOCUS_CENTER_IMMEDIATE

		@Deprecated("Use interpolator api instead")
		public const val EASE_OUT_QUAD: Int = 1

		@Deprecated("Use interpolator api instead")
		public const val EASE_IN_OUT_QUAD: Int = 2

		public const val PAN_LIMIT_INSIDE: Int = 1
		public const val PAN_LIMIT_OUTSIDE: Int = 2
		public const val PAN_LIMIT_CENTER: Int = 3

		private val VALID_PAN_LIMITS = PAN_LIMIT_INSIDE..PAN_LIMIT_CENTER

		public const val SCALE_TYPE_CENTER_INSIDE: Int = 1
		public const val SCALE_TYPE_CENTER_CROP: Int = 2
		public const val SCALE_TYPE_CUSTOM: Int = 3
		public const val SCALE_TYPE_START: Int = 4

		private val VALID_SCALE_TYPES = SCALE_TYPE_CENTER_INSIDE..SCALE_TYPE_START

		public const val ORIGIN_ANIM: Int = 1
		public const val ORIGIN_TOUCH: Int = 2
		public const val ORIGIN_FLING: Int = 3
		public const val ORIGIN_DOUBLE_TAP_ZOOM: Int = 4

		public const val RESTORE_STRATEGY_NONE: Int = 0
		public const val RESTORE_STRATEGY_IMMEDIATE: Int = 1
		public const val RESTORE_STRATEGY_DEFERRED: Int = 2

		@JvmStatic
		@Deprecated("This should be managed in decoder", level = DeprecationLevel.ERROR)
		public var preferredBitmapConfig: Bitmap.Config? = null
	}
}
