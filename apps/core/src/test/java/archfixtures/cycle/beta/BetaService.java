package archfixtures.cycle.beta;

import archfixtures.cycle.alpha.AlphaService;

public class BetaService {
    public AlphaService alpha() {
        return null;
    }
}
