<script setup lang="ts">
import { ShoppingBag } from '@lucide/vue'
</script>

<template>
  <div class="brand">
    <span class="brand-mark" aria-hidden="true"><ShoppingBag :size="21" :stroke-width="2.2" /></span>
    <span class="brand-name">ShopPilot <span>AI</span></span>
  </div>
</template>
