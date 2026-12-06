import { createApp } from 'vue'
import { createPinia } from 'pinia'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/dropdown/style/css'
import 'element-plus/es/components/dropdown-item/style/css'
import 'element-plus/es/components/dropdown-menu/style/css'
import 'element-plus/es/components/drawer/style/css'
import './styles/base.css'
import './styles/commerce.css'
import App from './App.vue'
import { createMerchantRouter } from './router'
import { useAuthStore } from './stores/auth'

const app = createApp(App)
const pinia = createPinia()
app.use(pinia)
app.use(createMerchantRouter(useAuthStore(pinia)))
app.mount('#app')
