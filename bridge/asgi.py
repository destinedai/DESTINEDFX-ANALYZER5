"""ASGI composition root; keep Bridge application logic out of app.py edits."""
import app as bridge_app
from discovery import router as support_router
from guards import install as install_guards
install_guards(bridge_app.app)
bridge_app.app.include_router(support_router)
app = bridge_app.app
