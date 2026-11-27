<template>
  <div class="flex h-full px-1 overflow-hidden">
    <covers-book-cover class="card-artwork" :library-item="libraryItem" :width="coverWidth" :book-cover-aspect-ratio="bookCoverAspectRatio" />
    <div class="grow px-2 audiobookSearchCardContent">
      <p class="truncate text-sm">{{ title }}</p>
      <p v-if="subtitle" class="truncate text-xs text-gray-300">{{ subtitle }}</p>
      <p class="text-xs text-gray-200 truncate">{{ $getString('LabelByAuthor', [authorName]) }}</p>
    </div>
    <button v-if="episode && episode.id" type="button" class="flex items-center justify-center w-12 min-w-12 h-12 rounded-full self-center" :aria-label="moreLabel" @click.stop.prevent="showMore">
      <span class="material-symbols text-2xl" aria-hidden="true">more_vert</span>
    </button>
  </div>
</template>

<script>
import queueActions from '@/mixins/queueActions'

export default {
  mixins: [queueActions],
  props: {
    episode: {
      type: Object,
      default: () => {}
    },
    libraryItem: {
      type: Object,
      default: () => {}
    }
  },
  data() {
    return {}
  },
  computed: {
    bookCoverAspectRatio() {
      return this.$store.getters['libraries/getBookCoverAspectRatio']
    },
    coverWidth() {
      if (this.bookCoverAspectRatio === 1) return 50 * 1.2
      return 50
    },
    media() {
      return this.libraryItem ? this.libraryItem.media || {} : {}
    },
    mediaMetadata() {
      return this.media.metadata || {}
    },
    mediaType() {
      return this.libraryItem ? this.libraryItem.mediaType : null
    },
    isPodcast() {
      return this.mediaType === 'podcast'
    },
    title() {
      return this.episode?.title || 'No Title'
    },
    moreLabel() {
      return this.$getString('LabelMoreOptionsFor', [this.title])
    },
    subtitle() {
      return this.mediaMetadata.title
    },
    authorName() {
      return this.mediaMetadata.author
    }
  },
  methods: {
    // Play Next / Add to Queue / Add to Playlist for this episode
    showMore() {
      this.openQueueActions(this.libraryItem, this.episode)
    }
  },
  mounted() {}
}
</script>

<style>
.audiobookSearchCardContent {
  width: calc(100% - 80px);
  display: flex;
  flex-direction: column;
  justify-content: center;
}
</style>
