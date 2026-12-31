<template>
  <svg class="flow" viewBox="0 0 680 440" preserveAspectRatio="none" aria-hidden="true" fill="none">
    <g v-for="i in 36" :key="i" :opacity="0.22 + i / 75" stroke="currentColor" stroke-width="1.2">
      <path :d="`M-20 ${50 + i * 8} C180 ${550 - i * 12} 360 ${-200 + i * 16} 700 ${120 + i * 7}`" />
    </g>
  </svg>
</template>
