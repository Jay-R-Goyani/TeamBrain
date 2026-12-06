"""TeamBrain sensitive-data worker: finds secrets and personal data in indexed documents."""

__version__ = "0.1.0"

# reported to core with every scan, so findings can be traced to the detector set that made them
SCANNER = f"sensitive-data/{__version__}"
