<script setup lang="ts">
defineProps<{ compact?: boolean }>()
</script>

<template>
  <div class="brand" aria-label="Penstock">
    <svg width="32" height="32" viewBox="0 0 32 32" aria-hidden="true">
      <rect width="32" height="32" rx="8" fill="#2366dc" />
      <path d="M8 24V8h11a6 6 0 0 1 0 12h-6m0-5h6" stroke="white" stroke-width="3" fill="none" />
    </svg>
    <span v-if="!compact">Penstock</span>
  </div>
</template>
